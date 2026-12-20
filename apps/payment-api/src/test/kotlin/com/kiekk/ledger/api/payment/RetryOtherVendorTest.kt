package com.kiekk.ledger.api.payment

import com.kiekk.ledger.api.callback.CallbackWorker
import com.kiekk.ledger.api.pg.PgProperties
import com.kiekk.ledger.api.pg.VendorProperties
import com.kiekk.ledger.api.pg.VendorRouter
import com.kiekk.ledger.api.pg.VendorState
import com.kiekk.ledger.api.sideeffect.SideEffectRepository
import com.kiekk.ledger.testing.runConcurrently
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.client.RestClient
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** 7-2단계: RETRY_OTHER_VENDOR 정책 (S-12, S-14, R-4, X-12) */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["ledger.pg.pending-policy=RETRY_OTHER_VENDOR"],
)
class RetryOtherVendorTest : PaymentTestSupport() {

    @Autowired
    lateinit var callbackWorker: CallbackWorker

    @Autowired
    lateinit var pgProperties: PgProperties

    @Autowired
    lateinit var pgCalls: PgCallRecorder

    @Autowired
    lateinit var applier: PaymentApplier

    @Autowired
    lateinit var points: PaymentPoints

    @Autowired
    lateinit var sideEffectRepository: SideEffectRepository

    @Autowired
    lateinit var transaction: TransactionTemplate

    private val pgB: RestClient by lazy { RestClient.create(pgMockB.baseUrl) }
    private val internalApi: RestClient by lazy { RestClient.create("http://localhost:$port") }

    private fun pgBLedger(): Map<*, *> = pgB.get().uri("/pg/admin/ledger").retrieve().body(Map::class.java)!!
    private fun payment(id: Long) = repository.findById(id)!!
    private fun seconds(n: Long) = Duration.ofSeconds(n)

    private fun block(vendor: String) {
        repeat(4) { vendorHealth.record(vendor, failed = true, elapsed = Duration.ZERO) }
        clock.advance(seconds(5))
        vendorHealth.record(vendor, failed = true, elapsed = Duration.ZERO)
        assertEquals(VendorState.OPEN, vendorHealth.state(vendor))
    }

    /**
     * 주문 order-1 의 결제 1번이 벤더 A 에서 결과를 모르는 채로 묶이고 A 가 차단된다.
     * [approvedAtA] 면 A 는 실제로 승인해 두었다. 콜백은 [callbackDrop] 이면 잃는다.
     */
    private fun stuckOnA(approvedAtA: Boolean, callbackDrop: Boolean = true, cardAmount: Long = 7_000, pointAmount: Long? = null): Long {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = approvedAtA, callbackDrop = callbackDrop))
        val stuck = pay(orderId = "order-1", cardAmount = cardAmount, pointAmount = pointAmount)
        assertEquals(HttpStatus.ACCEPTED, stuck.status)
        pgMock.awaitCallbacksDelivered()
        block("A")
        return stuck.paymentId
    }

    private fun retry(key: String = "retry-key", cardAmount: Long = 7_000, pointAmount: Long? = null) =
        pay(orderId = "order-1", cardAmount = cardAmount, pointAmount = pointAmount, idempotencyKey = key)

    // ---- 완료 기준 2

    @Test
    fun `차단 중인 벤더에 묶인 결제가 있으면 그 결제를 실패로 확정하고 다른 벤더로 새 결제를 만든다`() {
        charge(10_000)
        val stuck = stuckOnA(approvedAtA = false, pointAmount = 3_000)
        assertEquals(7_000L to 3_000L, wallet())

        val retried = retry(pointAmount = 3_000)

        assertEquals(HttpStatus.OK to "APPROVED", retried.status to retried.paymentStatus)
        assertEquals("B", payment(retried.paymentId).pgVendor)
        assertEquals(PaymentStatus.FAILED to PaymentService.RETRIED_ON_OTHER_VENDOR, payment(stuck).let { it.status to it.failureReason })
        // 기존 결제의 보류는 풀리고 새 결제의 포인트가 확정됐다.
        assertEquals(listOf("HOLD", "RELEASE"), ledgerOf(stuck))
        assertEquals(listOf("HOLD", "CAPTURE"), ledgerOf(retried.paymentId))
        assertEquals(7_000L to 0L, wallet())
        assertEquals(7_000, pgBLedger()["approvedAmount"])
        // 같은 새 요청을 다시 보내면 같은 결제가 나온다.
        assertEquals(retried.paymentId, retry(pointAmount = 3_000).paymentId)

        // A 가 돌아온 뒤 확인해 보니 A 에는 승인이 없었다. 취소할 것이 없다.
        clock.advance(seconds(30))
        sideEffectWorker.processOnce()
        assertEquals("FAILED" to "PG_NOT_APPROVED", sideEffects().single().let { it["status"] to it["last_error"] })
        assertInvariantsHold()
    }

    // ---- 완료 기준 4 (X-12)

    @Test
    fun `기존 벤더가 승인해 둔 결제였으면 벤더가 돌아온 뒤 그 승인을 취소한다`() {
        val stuck = stuckOnA(approvedAtA = true)
        val retried = retry()
        assertEquals("B", payment(retried.paymentId).pgVendor)
        // 지금은 한 주문이 두 벤더에서 승인돼 있다. 이 정책이 감수하는 구간이다.
        assertEquals(listOf("V4", "V9"), checker.checkAll().results.filterNot { it.passed }.map { it.id })

        // A 가 차단인 동안에는 취소를 보낼 수 없다. 시도 횟수도 쓰지 않는다.
        assertEquals(0, sideEffectWorker.processOnce())
        assertEquals("RETRY" to 0, sideEffects().single().let { it["status"] to it["attempt"] })

        clock.advance(seconds(30))
        makeDue("side_effect")
        assertEquals(1, sideEffectWorker.processOnce())

        // 결제는 되살리지 않는다. A 의 승인만 취소됐다.
        assertEquals(PaymentStatus.FAILED, statusOf(stuck))
        assertEquals(PaymentStatus.APPROVED, statusOf(retried.paymentId))
        assertEquals(0 to 7_000, pgLedger()["approvedAmount"] to pgBLedger()["approvedAmount"])
        assertEquals(listOf("QUERY" to "APPROVED", "CANCEL" to "CANCELED"), attempts().filter { it["caller"] == "SIDE_EFFECT" }.map { it["operation"] to it["result"] })
        assertInvariantsHold()
    }

    @Test
    fun `기존 벤더의 승인 콜백이 뒤늦게 와도 결제를 되살리지 않고 취소로 끝난다`() {
        val stuck = stuckOnA(approvedAtA = true, callbackDrop = false)
        val retried = retry()

        clock.advance(seconds(30))
        callbackWorker.processOnce()
        sideEffectWorker.processOnce()

        assertEquals(PaymentStatus.FAILED to PaymentStatus.APPROVED, statusOf(stuck) to statusOf(retried.paymentId))
        assertEquals(1, sideEffects().size)
        assertEquals(0 to 7_000, pgLedger()["approvedAmount"] to pgBLedger()["approvedAmount"])
        assertInvariantsHold()
    }

    @Test
    fun `취소할 승인이 없다고 확인한 뒤에 기존 벤더가 승인하면 대사가 찾아 취소를 다시 실행하게 한다`() {
        val stuck = stuckOnA(approvedAtA = false)
        retry()
        clock.advance(seconds(30))
        sideEffectWorker.processOnce()
        assertEquals("FAILED", sideEffects().single()["status"])
        // 취소할 승인이 없다고 확인한 뒤에 A 가 그 요청을 처리했다.
        pg.post().uri("/pg/v1/payments").contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", stuck.toString())
            .body(mapOf("merchantPaymentId" to stuck.toString(), "merchantOrderId" to "order-1", "amount" to 7_000))
            .retrieve().toBodilessEntity()

        internalApi.post().uri("/internal/reconciliations?vendor=A&date={d}", LocalDate.now(ZoneOffset.UTC).toString())
            .retrieve().toBodilessEntity()

        // 포기했던 PG 취소 기록을 대사가 되살린다.
        val diff = jdbc.sql("SELECT kind, handling FROM reconciliation_diff").query().listOfRows().single()
        assertEquals("STATUS_MISMATCH" to "AUTO_FIXED", diff["kind"] to diff["handling"])
        assertEquals("PENDING" to 0, sideEffects().single().let { it["status"] to it["attempt"] })

        assertEquals(1, sideEffectWorker.processOnce())

        assertEquals(PaymentStatus.FAILED, statusOf(stuck))
        assertEquals(0 to 7_000, pgLedger()["approvedAmount"] to pgBLedger()["approvedAmount"])
        assertInvariantsHold()
    }

    // ---- 완료 기준 3

    @Test
    fun `벤더가 차단 중이 아니면 묶인 결제가 있어도 409 다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true, callbackDrop = true))
        val stuck = pay(orderId = "order-1").paymentId

        assertEquals(HttpStatus.CONFLICT, retry().status)
        assertEquals(PaymentStatus.UNKNOWN, statusOf(stuck))
    }

    @Test
    fun `벤더가 차단 중이 아니면 라우터가 다른 벤더를 골라도 새 결제를 만들지 않는다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true, callbackDrop = true))
        val stuck = pay(orderId = "order-1").paymentId
        // 가중치대로 나누다 보면 A 가 정상이어도 새 요청이 B 로 배정될 수 있다. 항상 B 를 고르는 라우터로 그 경우를 만든다.
        val routedToB = PaymentService(
            repository,
            VendorRouter(listOf(VendorProperties("A", "http://unused", 0), VendorProperties("B", "http://unused", 100)), vendorHealth, Random()),
            vendorHealth, pgProperties, pgCalls, applier, points, sideEffectRepository, transaction,
        )

        assertFailsWith<OrderAlreadyHasPaymentException> {
            routedToB.request(PaymentCommand(1, "retry-key", "order-1", cardAmount = 7_000))
        }
        assertEquals(PaymentStatus.UNKNOWN, statusOf(stuck))
        assertEquals(0, (pgBLedger()["transactions"] as List<*>).size)
    }

    @Test
    fun `기존 결제가 승인됐거나 아직 요청 중이면 벤더가 차단 중이어도 409 다`() {
        val approved = pay(orderId = "order-1").paymentId
        block("A")
        assertEquals(HttpStatus.CONFLICT, retry().status)
        assertEquals(PaymentStatus.APPROVED, statusOf(approved))

        val requested = repository.insertIfAbsent(
            memberId = 1, idempotencyKey = "key-2", orderId = "order-2", pointAmount = 0, cardAmount = 7_000, pgVendor = "A",
        )!!.id
        assertEquals(HttpStatus.CONFLICT, pay(orderId = "order-2", idempotencyKey = "retry-2").status)
        assertEquals(PaymentStatus.REQUESTED, statusOf(requested))
        assertEquals(0, sideEffects().size)
    }

    @Test
    fun `다른 회원의 결제는 건드리지 않고 409 다`() {
        val stuck = stuckOnA(approvedAtA = false)

        assertEquals(HttpStatus.CONFLICT, pay(orderId = "order-1", idempotencyKey = "retry-key", memberId = 2).status)
        assertEquals(PaymentStatus.UNKNOWN, statusOf(stuck))
    }

    @Test
    fun `보낼 다른 벤더가 없으면 기존 결제를 건드리지 않고 503 이다`() {
        charge(10_000)
        val stuck = stuckOnA(approvedAtA = false, pointAmount = 3_000)
        block("B")

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, retry(pointAmount = 3_000).status)
        assertEquals(PaymentStatus.UNKNOWN, statusOf(stuck))
        assertEquals(7_000L to 3_000L, wallet())
        assertEquals(0, sideEffects().size)
    }

    @Test
    fun `새 결제의 포인트가 모자라면 기존 결제도 그대로 둔다`() {
        charge(3_000)
        val stuck = stuckOnA(approvedAtA = false, pointAmount = 3_000)

        // 기존 보류 3000 이 풀려도 5000 은 모자란다.
        assertEquals(422, retry(cardAmount = 5_000, pointAmount = 5_000).status.value())

        assertEquals(PaymentStatus.UNKNOWN, statusOf(stuck))
        assertEquals(0L to 3_000L, wallet())
        assertNull(repository.findByIdempotencyKey(1, "retry-key"))
        assertEquals(0, sideEffects().size)
    }

    // ---- 완료 기준 5

    @Test
    fun `같은 주문의 새 요청이 동시에 여러 개 와도 새 결제는 1건이고 포인트 해제도 한 번이다`() {
        charge(10_000)
        val stuck = stuckOnA(approvedAtA = true, pointAmount = 3_000)
        // B 를 느리게 해서 요청이 확실히 겹치게 한다.
        (2L..6L).forEach { id ->
            pgB.put().uri("/pg/admin/scenarios/{id}", id.toString()).contentType(MediaType.APPLICATION_JSON)
                .body(mapOf("steps" to listOf(step(responseDelayMs = 200)))).retrieve().toBodilessEntity()
        }

        val results = runConcurrently(4) { retry(key = "retry-$it", pointAmount = 3_000) }.map { it.getOrThrow() }

        assertEquals(listOf(200, 409, 409, 409), results.map { it.status.value() }.sorted())
        assertEquals(
            listOf("FAILED", "APPROVED"),
            jdbc.sql("SELECT status FROM payment WHERE order_id = 'order-1' ORDER BY id").query(String::class.java).list(),
        )
        assertEquals(listOf("HOLD", "RELEASE"), ledgerOf(stuck))
        assertEquals(7_000L to 0L, wallet())
        assertEquals(1, (pgBLedger()["transactions"] as List<*>).size)
        assertEquals(1, sideEffects().size)

        clock.advance(seconds(30))
        sideEffectWorker.processOnce()
        assertInvariantsHold()
    }
}
