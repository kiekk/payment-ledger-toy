package com.kiekk.ledger.api.payment

import com.kiekk.ledger.api.callback.CallbackWorker
import com.kiekk.ledger.api.invariant.Invariants
import com.kiekk.ledger.testing.runConcurrently
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.transaction.support.TransactionTemplate
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 5단계 완료 기준 1~5: 포인트와 카드를 함께 쓰는 결제 (P-4, P-7 ~ P-10, T-3 ~ T-5, X-4, X-9) */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PointPaymentTest : PaymentTestSupport() {

    @Autowired
    lateinit var applier: PaymentApplier

    @Autowired
    lateinit var points: PaymentPoints

    @Autowired
    lateinit var callbackWorker: CallbackWorker

    @Autowired
    lateinit var transaction: TransactionTemplate

    private fun paymentCount(): Long = jdbc.sql("SELECT count(*) FROM payment").query(Long::class.java).single()

    // ---- 완료 기준 1

    @Test
    fun `포인트와 카드를 함께 쓰면 포인트를 보류하고 PG 승인 뒤 확정한다`() {
        charge(10_000)

        val result = pay(cardAmount = 7_000, pointAmount = 3_000)

        assertEquals(HttpStatus.OK to "APPROVED", result.status to result.paymentStatus)
        assertEquals(3_000, result.body!!["pointAmount"])
        assertEquals(7_000L to 0L, wallet())
        assertEquals(listOf("HOLD", "CAPTURE"), ledgerOf(result.paymentId))
        // PG 에는 카드 금액만 간다.
        assertEquals(7_000, pgLedger()["approvedAmount"])
        assertInvariantsHold()
    }

    @Test
    fun `잔액이 모자라면 422 이고 결제도 보류도 PG 호출도 없다`() {
        charge(2_999)

        val result = pay(cardAmount = 7_000, pointAmount = 3_000)

        assertEquals(422, result.status.value())
        assertEquals(0, paymentCount())
        assertEquals(2_999L to 0L, wallet())
        assertEquals(0, pgTransactionCount())
        assertInvariantsHold()

        // 결제가 만들어지지 않았으므로 같은 주문, 같은 멱등 키로 다시 요청할 수 있다.
        charge(1)
        assertEquals("APPROVED", pay(cardAmount = 7_000, pointAmount = 3_000).paymentStatus)
    }

    @Test
    fun `지갑이 없는 회원이 포인트를 쓰려 하면 422 다`() {
        assertEquals(422, pay(cardAmount = 7_000, pointAmount = 1).status.value())
        assertEquals(0, paymentCount())
    }

    @Test
    fun `같은 지갑으로 동시에 결제해도 잔액이 허용하는 만큼만 만들어진다`() {
        charge(10_000)

        val statuses = runConcurrently(5) { index -> pay(orderId = "order-$index", cardAmount = 1_000, pointAmount = 3_000) }
            .map { it.getOrThrow().status.value() }

        assertEquals(mapOf(200 to 3, 422 to 2), statuses.groupingBy { it }.eachCount())
        assertEquals(3, paymentCount())
        assertEquals(1_000L to 0L, wallet())
        assertInvariantsHold()
    }

    @Test
    fun `같은 멱등 키로 다시 요청해도 보류는 한 번이다`() {
        charge(10_000)

        val first = pay(cardAmount = 7_000, pointAmount = 3_000)
        val second = pay(cardAmount = 7_000, pointAmount = 3_000)

        assertEquals(first.paymentId, second.paymentId)
        assertEquals(7_000L to 0L, wallet())
        assertEquals(listOf("HOLD", "CAPTURE"), ledgerOf(first.paymentId))
    }

    // ---- 완료 기준 2

    @Test
    fun `PG 가 거절하면 FAILED 이고 보류한 포인트를 해제한다`() {
        charge(10_000)
        pgScenario(1, step(responseFault = "DECLINE_LIMIT"))

        val result = pay(cardAmount = 7_000, pointAmount = 3_000)

        assertEquals("FAILED", result.paymentStatus)
        assertEquals(10_000L to 0L, wallet())
        assertEquals(listOf("HOLD", "RELEASE"), ledgerOf(result.paymentId))
        assertInvariantsHold()
    }

    // ---- 완료 기준 3

    @Test
    fun `PG 결과를 모르면 보류를 유지하고 복구가 승인을 확인하면 확정한다`() {
        charge(10_000)
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true, callbackDrop = true))

        val result = pay(cardAmount = 7_000, pointAmount = 3_000)

        assertEquals(HttpStatus.ACCEPTED to "PENDING", result.status to result.paymentStatus)
        assertEquals(7_000L to 3_000L, wallet())
        assertEquals(listOf("HOLD"), ledgerOf(result.paymentId))
        // 보류 3000 = 결과가 정해지지 않은 결제의 포인트 3000
        assertTrue(checker.check(Invariants.V8).passed)

        recovery.recoverOnce()

        assertEquals(PaymentStatus.APPROVED, statusOf(result.paymentId))
        assertEquals(7_000L to 0L, wallet())
        assertEquals(listOf("HOLD", "CAPTURE"), ledgerOf(result.paymentId))
        assertInvariantsHold()
    }

    @Test
    fun `PG 결과를 모르다가 기록 없음으로 실패가 확정되면 보류를 해제한다`() {
        charge(10_000)
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = false))
        val paymentId = pay(cardAmount = 7_000, pointAmount = 3_000).paymentId
        assertEquals(7_000L to 3_000L, wallet())

        ageBy(paymentId, seconds = 61)
        recovery.recoverOnce()

        assertEquals(PaymentStatus.FAILED, statusOf(paymentId))
        assertEquals(10_000L to 0L, wallet())
        assertEquals(listOf("HOLD", "RELEASE"), ledgerOf(paymentId))
        assertInvariantsHold()
    }

    /** X-9: 결제 행 저장과 보류는 커밋됐고, PG 호출 직후 결과를 적용하기 전에 서버가 죽었다 */
    @Test
    fun `PG 호출 직후 죽어 REQUESTED 와 보류로 남은 결제를 복구가 확정한다`() {
        charge(10_000)
        val paymentId = requestedPaymentWithHold()
        approveAtPg(paymentId, 7_000)
        assertEquals(7_000L to 3_000L, wallet())

        ageBy(paymentId, seconds = 11)
        recovery.recoverOnce()

        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertEquals(7_000L to 0L, wallet())
        assertInvariantsHold()
    }

    /** X-9: PG 를 부르기도 전에 죽었다. 보류가 영구히 남지 않는다 */
    @Test
    fun `PG 호출 전에 죽어 REQUESTED 와 보류로 남은 결제는 기한 뒤 실패로 확정되고 보류가 풀린다`() {
        charge(10_000)
        val paymentId = requestedPaymentWithHold()

        ageBy(paymentId, seconds = 61)
        recovery.recoverOnce()

        assertEquals(PaymentStatus.FAILED, statusOf(paymentId))
        assertEquals(10_000L to 0L, wallet())
        assertInvariantsHold()
    }

    // ---- 완료 기준 4

    @Test
    fun `카드 금액이 0 이면 PG 를 부르지 않고 바로 승인한다`() {
        charge(10_000)

        val result = pay(cardAmount = 0, pointAmount = 3_000)

        assertEquals(HttpStatus.OK to "APPROVED", result.status to result.paymentStatus)
        assertEquals(7_000L to 0L, wallet())
        assertEquals(listOf("HOLD", "CAPTURE"), ledgerOf(result.paymentId))
        assertEquals(0, pgTransactionCount())
        assertEquals(0, attempts().size)
        assertInvariantsHold()
    }

    @Test
    fun `카드 금액이 0 인 결제도 잔액이 모자라면 422 이고 결제를 만들지 않는다`() {
        charge(2_000)

        assertEquals(422, pay(cardAmount = 0, pointAmount = 3_000).status.value())
        assertEquals(0, paymentCount())
        assertEquals(2_000L to 0L, wallet())
    }

    // ---- 완료 기준 5

    @Test
    fun `응답, 콜백, 복구가 같은 승인을 동시에 적용해도 확정 원장은 한 줄이다`() {
        charge(10_000)
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true))
        val paymentId = pay(cardAmount = 7_000, pointAmount = 3_000).paymentId
        pgMock.awaitCallbacksDelivered()
        val transactionKey = ((pgLedger()["transactions"] as List<*>).single() as Map<*, *>)["transactionKey"] as String

        val applied = runConcurrently(9) { index ->
            when (index % 3) {
                0 -> applier.apply(paymentId, PaymentOutcome.Approved(transactionKey))
                1 -> recovery.recoverOnce() == 1
                else -> callbackWorker.processOnce().let { false }
            }
        }.map { it.getOrThrow() }

        // 응답 적용과 복구 가운데 상태를 바꿨다고 답한 쪽은 많아야 하나다 (콜백이 바꿨으면 0).
        assertTrue(applied.count { it } <= 1, applied.toString())
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertEquals(listOf("HOLD", "CAPTURE"), ledgerOf(paymentId))
        assertEquals(7_000L to 0L, wallet())
        assertInvariantsHold()
    }

    @Test
    fun `승인과 실패가 동시에 와도 확정과 해제 가운데 하나만 기록된다`() {
        charge(10_000)
        val paymentId = requestedPaymentWithHold()

        runConcurrently(10) { index ->
            applier.apply(paymentId, if (index % 2 == 0) PaymentOutcome.Approved("A-tx") else PaymentOutcome.Failed("X"))
        }.forEach { it.getOrThrow() }

        val ledger = ledgerOf(paymentId)
        assertEquals(2, ledger.size, ledger.toString())
        when (statusOf(paymentId)) {
            PaymentStatus.APPROVED -> assertEquals(listOf("HOLD", "CAPTURE") to (7_000L to 0L), ledger to wallet())
            else -> assertEquals(listOf("HOLD", "RELEASE") to (10_000L to 0L), ledger to wallet())
        }
        listOf(Invariants.V1, Invariants.V2, Invariants.V8).forEach { assertTrue(checker.check(it).passed, it.id) }
    }

    /** 결제 요청의 첫 트랜잭션(결제 행 저장 + 보류)까지만 끝난 상태를 만든다 */
    private fun requestedPaymentWithHold(): Long = transaction.execute {
        val payment = repository.insertIfAbsent(
            memberId = 1, idempotencyKey = "key-1", orderId = "order-1",
            pointAmount = 3_000, cardAmount = 7_000, pgVendor = "A",
        )!!
        check(points.hold(payment))
        payment.id
    }

    private fun approveAtPg(paymentId: Long, amount: Long) {
        pg.post().uri("/pg/v1/payments")
            .contentType(MediaType.APPLICATION_JSON)
            .header("Idempotency-Key", paymentId.toString())
            .body(mapOf("merchantPaymentId" to paymentId.toString(), "merchantOrderId" to "order-1", "amount" to amount))
            .retrieve().toBodilessEntity()
    }
}
