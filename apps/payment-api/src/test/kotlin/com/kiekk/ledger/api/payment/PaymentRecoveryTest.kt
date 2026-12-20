package com.kiekk.ledger.api.payment

import com.kiekk.ledger.testing.runConcurrently
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 완료 기준 4, 10, 11: 결과가 정해지지 않은 결제를 PG 조회로 확정한다 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PaymentRecoveryTest : PaymentTestSupport() {

    @Test
    fun `처리한 뒤 타임아웃으로 UNKNOWN 이 된 결제를 복구가 APPROVED 로 확정한다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true))
        val paymentId = pay(cardAmount = 7_000).paymentId
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))
        // 확정되기 전에는 내부 승인 0원, PG 승인 7000원이라 V4 가 어긋나 있다.
        assertEquals(listOf("V4"), checker.checkAll().results.filterNot { it.passed }.map { it.id })

        val recovered = recovery.recoverOnce()

        assertEquals(1, recovered)
        val payment = repository.findById(paymentId)!!
        assertEquals(PaymentStatus.APPROVED, payment.status)
        assertTrue(payment.pgTransactionKey!!.startsWith("A-"))
        assertEquals("APPROVED", getPayment(paymentId).paymentStatus)
        assertInvariantsHold()
    }

    @Test
    fun `복구가 조회한 것도 payment_attempt 에 남는다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true))
        pay()

        recovery.recoverOnce()

        assertEquals(
            listOf(Triple("APPROVE", "REQUEST", "UNKNOWN"), Triple("QUERY", "RECOVERY", "APPROVED")),
            attempts().map { Triple(it["operation"], it["caller"], it["result"]) },
        )
    }

    @Test
    fun `PG 에 거절로 남아 있으면 FAILED 로 확정한다`() {
        // 거절로 처리한 뒤 응답만 5xx 로 떨어뜨릴 수는 없어서, PG 에 거절 기록을 직접 만든다.
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = false))
        val paymentId = pay().paymentId
        pgScenario(1, step(onCall = 2, responseFault = "DECLINE_LIMIT"))
        approveAtPg(paymentId, 7_000)

        recovery.recoverOnce()

        val payment = repository.findById(paymentId)!!
        assertEquals(PaymentStatus.FAILED to "LIMIT_EXCEEDED", payment.status to payment.failureReason)
        assertInvariantsHold()
    }

    @Test
    fun `PG 에 기록이 없어도 기한 전이면 그대로 둔다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = false))
        val paymentId = pay().paymentId

        val recovered = recovery.recoverOnce()

        assertEquals(0, recovered)
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))
        assertEquals("NOT_FOUND", attempts().last()["result"])
    }

    @Test
    fun `PG 에 기록이 없고 기한이 지났으면 FAILED 로 확정한다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = false))
        val paymentId = pay().paymentId
        ageBy(paymentId, seconds = 61)

        recovery.recoverOnce()

        val payment = repository.findById(paymentId)!!
        assertEquals(PaymentStatus.FAILED to "PG_NO_RECORD", payment.status to payment.failureReason)
        assertEquals("FAILED", getPayment(paymentId).paymentStatus)
        assertInvariantsHold()
    }

    @Test
    fun `조회가 실패하면 기한이 지났어도 아무것도 확정하지 않는다`() {
        pgScenario(
            1,
            step(responseFault = "TIMEOUT", processBeforeFault = true),
            step(operation = "QUERY", onCall = 1, responseFault = "SERVER_ERROR"),
        )
        val paymentId = pay().paymentId
        ageBy(paymentId, seconds = 3_600)

        assertEquals(0, recovery.recoverOnce())
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))

        // 다음 주기에 조회가 되면 확정한다.
        assertEquals(1, recovery.recoverOnce())
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
    }

    /** X-9 */
    @Test
    fun `PG 호출 직후 서버가 죽어 REQUESTED 로 남은 결제를 복구가 확정한다`() {
        val paymentId = insertRequestedPayment(orderId = "order-1", cardAmount = 7_000)
        approveAtPg(paymentId, 7_000)
        ageBy(paymentId, seconds = 11)

        recovery.recoverOnce()

        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertInvariantsHold()
    }

    @Test
    fun `방금 만들어진 REQUESTED 결제는 복구가 건드리지 않는다`() {
        val paymentId = insertRequestedPayment(orderId = "order-1", cardAmount = 7_000)

        assertEquals(0, recovery.recoverOnce())
        assertEquals(PaymentStatus.REQUESTED, statusOf(paymentId))
        assertEquals(0, attempts().size)
    }

    @Test
    fun `확정된 결제는 복구 대상이 아니다`() {
        pay(orderId = "order-1")
        pgScenario(2, step(responseFault = "DECLINE_LIMIT"))
        pay(orderId = "order-2")
        val attemptsBefore = attempts().size

        assertEquals(0, recovery.recoverOnce())
        assertEquals(attemptsBefore, attempts().size)
    }

    @Test
    fun `PG 에서 승인됐다가 취소된 결제는 CANCELED 로 확정한다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true))
        val paymentId = pay().paymentId
        val transactionKey = ((pgLedger()["transactions"] as List<*>).single() as Map<*, *>)["transactionKey"]
        pg.post().uri("/pg/v1/payments/{key}/cancel", transactionKey).retrieve().toBodilessEntity()

        assertEquals(1, recovery.recoverOnce())

        assertEquals(PaymentStatus.CANCELED, statusOf(paymentId))
        assertInvariantsHold()
    }

    /** R-5 */
    @Test
    fun `복구를 동시에 여러 번 돌려도 결과가 같다`() {
        (1L..5L).forEach { id ->
            pgScenario(id, step(responseFault = "SERVER_ERROR", processBeforeFault = true))
            pay(orderId = "order-$id", cardAmount = 1_000 * id)
        }

        val recovered = runConcurrently(4) { recovery.recoverOnce() }.sumOf { it.getOrThrow() }

        // 네 번 돌았어도 결제마다 적용은 한 번이다.
        assertEquals(5, recovered)
        assertTrue((1L..5L).all { statusOf(it) == PaymentStatus.APPROVED })
        assertEquals(15_000, pgLedger()["approvedAmount"])
        assertInvariantsHold()
    }

    private fun insertRequestedPayment(orderId: String, cardAmount: Long): Long =
        repository.insertIfAbsent(
            memberId = 1, idempotencyKey = "key-$orderId", orderId = orderId,
            pointAmount = 0, cardAmount = cardAmount, pgVendor = "A",
        )!!.id

    /** 결제 서버를 거치지 않고 PG 에 직접 승인을 요청한다. 결제 서버가 보냈을 요청과 같은 모양이다 */
    private fun approveAtPg(paymentId: Long, amount: Long) {
        pg.post().uri("/pg/v1/payments")
            .contentType(MediaType.APPLICATION_JSON)
            .header("Idempotency-Key", paymentId.toString())
            .body(mapOf("merchantPaymentId" to paymentId.toString(), "merchantOrderId" to "order-1", "amount" to amount))
            .retrieve().toBodilessEntity()
    }
}
