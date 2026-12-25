package com.kiekk.ledger.api.payment

import com.kiekk.ledger.api.callback.CallbackUrl
import com.kiekk.ledger.api.callback.CallbackWorker
import com.kiekk.ledger.api.pg.PgClients
import com.kiekk.ledger.api.pg.PgProperties
import com.kiekk.ledger.api.pg.VendorHealth
import com.kiekk.ledger.api.pg.VendorRouter
import com.kiekk.ledger.api.pg.VendorState
import com.kiekk.ledger.api.sideeffect.SideEffectRepository
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.client.RestClient
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Random
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 7-1단계: 벤더 장애와 자동 전환 (S-1 ~ S-13, S-15, S-16, F-8, X-11, X-13, E-12) */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class VendorFailoverTest : PaymentTestSupport() {

    @Autowired
    lateinit var callbackWorker: CallbackWorker

    @Autowired
    lateinit var pgClients: PgClients

    @Autowired
    lateinit var pgProperties: PgProperties

    @Autowired
    lateinit var callbackUrl: CallbackUrl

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

    private fun vendorOf(paymentId: Long): String = repository.findById(paymentId)!!.pgVendor

    private fun pgBLedger(): Map<*, *> = pgB.get().uri("/pg/admin/ledger").retrieve().body(Map::class.java)!!

    private fun vendorStatus(): Map<String, Pair<Any?, Any?>> =
        (internalApi.get().uri("/internal/vendors").retrieve().body(List::class.java)!!).map { it as Map<*, *> }
            .associate { it["vendor"] as String to (it["state"] to it["effectiveWeight"]) }

    private fun healthEvents(): List<Triple<Any?, Any?, Any?>> =
        jdbc.sql("SELECT pg_vendor, from_state, to_state FROM vendor_health_event ORDER BY id").query().listOfRows()
            .map { Triple(it["pg_vendor"], it["from_state"], it["to_state"]) }

    private fun attemptsOf(caller: String): List<Map<String, Any?>> = attempts().filter { it["caller"] == caller }

    private fun seconds(n: Long) = Duration.ofSeconds(n)

    /** 이 서버의 판정기가 그 벤더를 차단하게 만든다: 기준을 넘는 실패가 지속 시간만큼 이어졌다 */
    private fun block(vendor: String, health: VendorHealth = vendorHealth) {
        repeat(4) { health.record(vendor, failed = true, elapsed = Duration.ZERO) }
        clock.advance(seconds(5))
        health.record(vendor, failed = true, elapsed = Duration.ZERO)
        assertEquals(VendorState.OPEN, health.state(vendor))
    }

    private fun reconcile(vendor: String): HttpStatusCode =
        internalApi.post().uri("/internal/reconciliations?vendor={v}&date={d}", vendor, LocalDate.now(ZoneOffset.UTC).toString())
            .exchange { _, response -> response.statusCode }

    // ---- 완료 기준 12 (E-12): 장애, 차단, 전환, 복귀

    @Test
    fun `벤더 A 가 전체 장애면 차단하고 새 결제를 B 로 보내며, A 가 돌아오면 A 의 결제를 A 로 확정한다`() {
        pg.put().uri("/pg/admin/outage").contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("startsAt" to Instant.now().minusSeconds(1).toString(), "endsAt" to Instant.now().plusSeconds(600).toString(), "fault" to "SERVER_ERROR"))
            .retrieve().toBodilessEntity()

        // 실패가 기준을 넘었지만 아직 지속 시간이 차지 않았다. 계속 A 로 간다.
        (1..4).forEach { assertEquals(HttpStatus.ACCEPTED, pay(orderId = "order-$it").status) }
        assertEquals("CLOSED" to 100.0, vendorStatus()["A"])
        clock.advance(seconds(5))
        assertEquals(HttpStatus.ACCEPTED, pay(orderId = "order-5").status)
        assertEquals("OPEN" to 0.0, vendorStatus()["A"])
        assertEquals(listOf("A", "A", "A", "A", "A"), (1L..5L).map(::vendorOf))

        // 새 결제는 B 로 간다.
        val switched = pay(orderId = "order-6", cardAmount = 6_000)
        assertEquals(HttpStatus.OK to "APPROVED", switched.status to switched.paymentStatus)
        assertEquals("B", vendorOf(switched.paymentId))
        assertEquals(6_000, pgBLedger()["approvedAmount"])

        // A 가 차단인 동안 A 의 결제는 쉰다. B 에 묻지도, B 로 다시 보내지도 않는다.
        (1L..5L).forEach { ageBy(it, seconds = 61) }
        assertEquals(0, recovery.recoverOnce())
        assertEquals(emptyList(), attemptsOf("RECOVERY"))

        // A 가 돌아왔다. 대기 시간이 지나면 줄인 가중치로 확인한다.
        pg.delete().uri("/pg/admin/outage").retrieve().toBodilessEntity()
        clock.advance(seconds(30))
        assertEquals("HALF_OPEN" to 50.0, vendorStatus()["A"])

        // 복구가 A 에 조회한다. A 에는 기록이 없으므로 기한이 지난 결제를 실패로 확정한다.
        assertEquals(5, recovery.recoverOnce())
        assertTrue((1L..5L).all { statusOf(it) == PaymentStatus.FAILED })
        assertEquals(5, attemptsOf("RECOVERY").count { it["result"] == "NOT_FOUND" })
        assertEquals(1, (pgBLedger()["transactions"] as List<*>).size)

        // 확인 호출이 성공해서 A 가 복귀했다.
        assertEquals("CLOSED" to 100.0, vendorStatus()["A"])
        assertEquals(
            listOf(Triple("A", "CLOSED", "OPEN"), Triple("A", "OPEN", "HALF_OPEN"), Triple("A", "HALF_OPEN", "CLOSED")),
            healthEvents(),
        )
        assertEquals("A", vendorOf(pay(orderId = "order-7").paymentId))
        assertInvariantsHold()
    }

    // ---- 완료 기준 6, 8 (S-10, S-13, X-11)

    @Test
    fun `A 에 승인 요청이 나간 직후 A 가 차단돼도 그 결제는 A 의 조회로만 확정되고 B 로 다시 나가지 않는다`() {
        (1L..4L).forEach { pgScenario(it, step(responseFault = "SERVER_ERROR")) }
        // 다섯 번째 결제는 A 가 승인했는데 응답과 콜백을 모두 잃었다.
        pgScenario(5, step(responseFault = "SERVER_ERROR", processBeforeFault = true, callbackDrop = true))
        (1..4).forEach { pay(orderId = "order-$it") }
        clock.advance(seconds(5))
        val inFlight = pay(orderId = "order-5", cardAmount = 5_000)
        assertEquals(HttpStatus.ACCEPTED, inFlight.status)
        assertEquals(VendorState.OPEN, vendorHealth.state("A"))

        // 같은 요청을 다시 보내면 같은 결제가 나온다. 같은 주문의 새 결제는 만들지 않는다 (WAIT).
        assertEquals(HttpStatus.ACCEPTED to 5L, pay(orderId = "order-5", cardAmount = 5_000).let { it.status to it.paymentId })
        assertEquals(HttpStatus.CONFLICT, pay(orderId = "order-5", cardAmount = 5_000, idempotencyKey = "another-key").status)
        assertEquals(0, recovery.recoverOnce())
        assertEquals(PaymentStatus.UNKNOWN, statusOf(5))
        assertEquals(5L, jdbc.sql("SELECT count(*) FROM payment").query(Long::class.java).single())

        clock.advance(seconds(30))
        recovery.recoverOnce()

        assertEquals(PaymentStatus.APPROVED, statusOf(5))
        // 그 결제에 대한 호출은 전부 A 로 갔다.
        assertEquals(listOf("A"), jdbc.sql("SELECT DISTINCT pg_vendor FROM payment_attempt").query(String::class.java).list())
        assertEquals(0, (pgBLedger()["transactions"] as List<*>).size)
        assertInvariantsHold()
    }

    // ---- 완료 기준 2 (S-5)

    @Test
    fun `PG 가 받아 보고 거절한 결제는 실패로 세지 않는다`() {
        (1L..5L).forEach { pgScenario(it, step(responseFault = "DECLINE_LIMIT")) }

        (1..4).forEach { pay(orderId = "order-$it") }
        clock.advance(seconds(5))
        pay(orderId = "order-5")

        assertEquals(VendorState.CLOSED, vendorHealth.state("A"))
        assertEquals(emptyList(), healthEvents())
        assertEquals("A", vendorOf(pay(orderId = "order-6").paymentId))
    }

    // ---- 완료 기준 4 (S-8)

    @Test
    fun `모든 벤더가 차단이면 503 이고 결제도 포인트 보류도 만들지 않는다`() {
        charge(10_000)
        val before = pay(orderId = "order-0", cardAmount = 1_000)
        block("A")
        block("B")

        val result = pay(orderId = "order-1", cardAmount = 7_000, pointAmount = 3_000)

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, result.status)
        assertEquals(1L, jdbc.sql("SELECT count(*) FROM payment").query(Long::class.java).single())
        assertEquals(10_000L to 0L, wallet())
        // 이미 만든 결제의 반복 요청은 그 결제를 그대로 돌려준다.
        assertEquals(HttpStatus.OK to before.paymentId, pay(orderId = "order-0", cardAmount = 1_000).let { it.status to it.paymentId })
        assertEquals(
            setOf(Triple("A", "CLOSED", "OPEN"), Triple("B", "CLOSED", "OPEN")),
            healthEvents().toSet(),
        )
    }

    // ---- 완료 기준 7 (S-11, F-8)

    @Test
    fun `환불할 벤더가 차단 중이면 PG 취소는 시도 횟수를 쓰지 않고 기다렸다가 복귀한 뒤에 나간다`() {
        charge(10_000)
        val paymentId = pay(cardAmount = 7_000, pointAmount = 3_000).paymentId
        assertEquals(HttpStatus.ACCEPTED, cancel(paymentId).status)
        block("A")

        // 테스트 설정의 재시도 한도는 3 이다. 그보다 많이 돌아도 한도를 쓰지 않는다.
        repeat(5) {
            assertEquals(0, sideEffectWorker.processOnce())
            makeDue("side_effect")
        }
        assertEquals("RETRY" to 0, sideEffects().single().let { it["status"] to it["attempt"] })
        assertEquals(emptyList(), attemptsOf("SIDE_EFFECT"))
        assertEquals(PaymentStatus.CANCEL_REQUESTED, statusOf(paymentId))

        clock.advance(seconds(30))
        assertEquals(1, sideEffectWorker.processOnce())

        assertEquals(PaymentStatus.CANCELED, statusOf(paymentId))
        assertEquals("DONE" to 1, sideEffects().single().let { it["status"] to it["attempt"] })
        assertEquals(10_000L to 0L, wallet())
        assertEquals(0, (pgBLedger()["transactions"] as List<*>).size)
        assertInvariantsHold()
    }

    @Test
    fun `콜백을 보낸 벤더가 차단 중이면 콜백 처리는 시도 횟수를 쓰지 않고 기다린다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true))
        val paymentId = pay().paymentId
        pgMock.awaitCallbacksDelivered()
        block("A")

        repeat(5) {
            assertEquals(0, callbackWorker.processOnce())
            makeDue()
        }
        val waiting = jdbc.sql("SELECT status, attempt FROM pg_callback_inbox").query().listOfRows().single()
        assertEquals("RETRY" to 0, waiting["status"] to waiting["attempt"])
        assertEquals(emptyList(), attemptsOf("CALLBACK"))
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))

        clock.advance(seconds(30))
        assertEquals(1, callbackWorker.processOnce())

        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertInvariantsHold()
    }

    @Test
    fun `대사는 벤더마다 따로 돌고, 차단 중인 벤더의 대사는 503 으로 쉰다`() {
        pay()
        block("A")
        pay(orderId = "order-2")

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, reconcile("A"))
        assertEquals(HttpStatus.OK, reconcile("B"))
        assertEquals(HttpStatus.NOT_FOUND, reconcile("C"))
        assertEquals(
            listOf("B" to 1),
            jdbc.sql("SELECT pg_vendor, compared_count FROM reconciliation_run").query().listOfRows().map { it["pg_vendor"] to it["compared_count"] },
        )

        clock.advance(seconds(30))
        assertEquals(HttpStatus.OK, reconcile("A"))
    }

    @Test
    fun `등록된 벤더의 콜백은 모두 받고 모르는 벤더의 콜백은 404 다`() {
        fun post(vendor: String) = internalApi.post().uri("/api/v1/pg/{v}/callbacks", vendor)
            .contentType(MediaType.APPLICATION_JSON).body("""{"eventId":"evt-$vendor","merchantPaymentId":"1"}""")
            .exchange { _, response -> response.statusCode }

        assertEquals(listOf(HttpStatus.OK, HttpStatus.OK, HttpStatus.NOT_FOUND), listOf(post("A"), post("B"), post("C")))
        assertEquals(listOf("A", "B"), jdbc.sql("SELECT pg_vendor FROM pg_callback_inbox ORDER BY id").query(String::class.java).list())
    }

    // ---- 완료 기준 10 (S-15, X-13)

    @Test
    fun `두 서버의 판정이 달라 결제가 A 와 B 로 갈려도 결과에 영향이 없다`() {
        // 두 번째 서버. DB 와 PG 는 같이 쓰고 건강 판정만 따로 갖는다.
        val otherHealth = VendorHealth(pgClients.vendors, pgProperties.health, clock)
        val otherServer = PaymentService(
            repository,
            VendorRouter(pgProperties.vendors, otherHealth, Random()),
            otherHealth,
            pgProperties,
            PgCallRecorder(pgClients, otherHealth, repository, callbackUrl, pgProperties),
            applier, points, sideEffectRepository, transaction,
        )
        charge(10_000)
        block("A", otherHealth)
        assertEquals(VendorState.CLOSED, vendorHealth.state("A"))

        val onThisServer = pay(orderId = "order-1", cardAmount = 7_000, pointAmount = 1_000).paymentId
        val onOtherServer = otherServer.request(PaymentCommand(1, "key-2", "order-2", cardAmount = 5_000, pointAmount = 2_000))

        assertEquals("A" to "B", vendorOf(onThisServer) to onOtherServer.pgVendor)
        assertEquals(PaymentStatus.APPROVED to PaymentStatus.APPROVED, statusOf(onThisServer) to onOtherServer.status)
        assertEquals(7_000 to 5_000, pgLedger()["approvedAmount"] to pgBLedger()["approvedAmount"])
        assertEquals(7_000L to 0L, wallet())

        // B 가 맡은 결제의 환불은 A 가 정상이라고 보는 이 서버에서도 B 로 간다.
        cancel(onOtherServer.id)
        assertEquals(1, sideEffectWorker.processOnce())
        assertEquals(PaymentStatus.CANCELED, statusOf(onOtherServer.id))
        assertEquals(7_000 to 0, pgLedger()["approvedAmount"] to pgBLedger()["approvedAmount"])
        assertNotNull(attemptsOf("SIDE_EFFECT").firstOrNull())
        assertInvariantsHold()
    }
}
