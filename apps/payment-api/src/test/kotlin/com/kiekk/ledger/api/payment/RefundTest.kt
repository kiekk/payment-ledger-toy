package com.kiekk.ledger.api.payment

import com.kiekk.ledger.api.callback.CallbackTestSupport
import com.kiekk.ledger.testing.runConcurrently
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 5단계 완료 기준 6~13: 환불과 부수효과 (F-1 ~ F-7, R-4, X-8) */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RefundTest : CallbackTestSupport() {

    /** 포인트 3000 + 카드 7000 으로 승인된 결제. 지갑은 (7000, 0) 이다 */
    private fun approvedPayment(): Long {
        charge(10_000)
        val result = pay(cardAmount = 7_000, pointAmount = 3_000)
        assertEquals("APPROVED", result.paymentStatus)
        return result.paymentId
    }

    private fun attemptsBy(caller: String) =
        attempts().filter { it["caller"] == caller }.map { it["operation"] to it["result"] }

    private fun effectStatuses(): List<String> = sideEffects().map { it["status"] as String }

    // ---- 완료 기준 6

    @Test
    fun `환불을 요청하면 CANCEL_REQUESTED 로 바꾸고 PG 취소를 기록만 한다`() {
        val paymentId = approvedPayment()

        val result = cancel(paymentId)

        assertEquals(HttpStatus.ACCEPTED to "PENDING", result.status to result.paymentStatus)
        assertEquals(PaymentStatus.CANCEL_REQUESTED, statusOf(paymentId))
        val effect = sideEffects().single()
        assertEquals(Triple("PG_CANCEL", paymentId, "PENDING"), Triple(effect["effect_type"], effect["payment_id"], effect["status"]))
        // 요청 안에서 PG 를 부르지 않았고 포인트도 아직 돌려주지 않았다.
        assertEquals(emptyList(), attemptsBy("SIDE_EFFECT"))
        assertEquals(7_000, pgLedger()["approvedAmount"])
        assertEquals(7_000L to 0L, wallet())
    }

    @Test
    fun `남의 결제는 404 이고 승인되지 않은 결제는 409 다`() {
        val paymentId = approvedPayment()
        assertEquals(HttpStatus.NOT_FOUND, cancel(paymentId, memberId = 2).status)
        assertEquals(HttpStatus.NOT_FOUND, cancel(999).status)

        pgScenario(2, step(responseFault = "DECLINE_LIMIT"))
        val failed = pay(orderId = "order-2").paymentId
        pgScenario(3, step(responseFault = "TIMEOUT", processBeforeFault = false))
        val unknown = pay(orderId = "order-3").paymentId

        assertEquals(HttpStatus.CONFLICT, cancel(failed).status)
        assertEquals(HttpStatus.CONFLICT, cancel(unknown).status)
        assertEquals(0, sideEffects().size)
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
    }

    // ---- 완료 기준 7, 8

    @Test
    fun `부수효과 워커가 PG 를 취소하면 CANCELED 로 바꾸고 포인트를 환불한다`() {
        val paymentId = approvedPayment()
        cancel(paymentId)

        assertEquals(1, sideEffectWorker.processOnce())

        assertEquals(PaymentStatus.CANCELED, statusOf(paymentId))
        assertEquals("CANCELED", getPayment(paymentId).paymentStatus)
        assertEquals(10_000L to 0L, wallet())
        assertEquals(listOf("HOLD", "CAPTURE", "REFUND"), ledgerOf(paymentId))
        assertEquals(0, pgLedger()["approvedAmount"])
        // 취소를 부르기 전에 조회한다.
        assertEquals(listOf("QUERY" to "APPROVED", "CANCEL" to "CANCELED"), attemptsBy("SIDE_EFFECT"))
        assertEquals(listOf("DONE"), effectStatuses())
        assertInvariantsHold()
    }

    /** F-3 */
    @Test
    fun `PG 취소가 처리된 뒤 타임아웃이면 다시 부르지 않고 조회로 취소를 확인한다`() {
        val paymentId = approvedPayment()
        pgScenario(paymentId, step(operation = "CANCEL", responseFault = "TIMEOUT", processBeforeFault = true))
        cancel(paymentId)

        assertEquals(0, sideEffectWorker.processOnce())

        // 취소됐는지 모른다. 결제도 포인트도 그대로 둔다.
        assertEquals(PaymentStatus.CANCEL_REQUESTED, statusOf(paymentId))
        assertEquals(7_000L to 0L, wallet())
        assertEquals(listOf("RETRY"), effectStatuses())

        makeDue("side_effect")
        assertEquals(1, sideEffectWorker.processOnce())

        assertEquals(PaymentStatus.CANCELED, statusOf(paymentId))
        assertEquals(10_000L to 0L, wallet())
        // 두 번째 시도는 조회에서 이미 취소된 것을 보고 취소를 부르지 않았다.
        assertEquals(
            listOf("QUERY" to "APPROVED", "CANCEL" to "UNKNOWN", "QUERY" to "CANCELED"),
            attemptsBy("SIDE_EFFECT"),
        )
        assertInvariantsHold()
    }

    @Test
    fun `부수효과도 선점 토큰으로 지킨다 - 리스가 지나 늦게 돌아온 워커의 환불은 롤백된다`() {
        val paymentId = approvedPayment()
        cancel(paymentId)
        val slow = sideEffectWorker.claim().single()
        assertEquals(0, sideEffectWorker.claim().size)
        expireLeases("side_effect")
        val fast = sideEffectWorker.claim().single()

        assertFalse(sideEffectWorker.process(slow))
        // PG 취소는 나갔지만 결제 적용과 환불은 되돌려졌다. 지금 선점을 가진 워커의 몫이다.
        assertEquals(PaymentStatus.CANCEL_REQUESTED, statusOf(paymentId))
        assertEquals(7_000L to 0L, wallet())

        assertTrue(sideEffectWorker.process(fast))
        assertEquals(PaymentStatus.CANCELED, statusOf(paymentId))
        assertEquals(listOf("HOLD", "CAPTURE", "REFUND"), ledgerOf(paymentId))
        assertInvariantsHold()
    }

    @Test
    fun `환불 요청 없이 PG 에서 취소된 결제도 콜백으로 CANCELED 가 되고 포인트를 환불한다`() {
        val paymentId = approvedPayment()
        cancelAtPg(repository.findById(paymentId)!!.pgTransactionKey!!)
        pgMock.awaitCallbacksDelivered()

        worker.processOnce()

        assertEquals(PaymentStatus.CANCELED, statusOf(paymentId))
        assertEquals(10_000L to 0L, wallet())
        assertEquals(listOf("HOLD", "CAPTURE", "REFUND"), ledgerOf(paymentId))
        assertInvariantsHold()
    }

    @Test
    fun `승인을 적용하기 전에 PG 에서 취소된 결제는 확정과 환불을 함께 남기고 CANCELED 가 된다`() {
        charge(10_000)
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true, callbackDrop = true))
        val paymentId = pay(cardAmount = 7_000, pointAmount = 3_000).paymentId
        val transactionKey = ((pgLedger()["transactions"] as List<*>).single() as Map<*, *>)["transactionKey"] as String
        cancelAtPg(transactionKey)

        recovery.recoverOnce()

        assertEquals(PaymentStatus.CANCELED, statusOf(paymentId))
        assertEquals(10_000L to 0L, wallet())
        assertEquals(listOf("HOLD", "CAPTURE", "REFUND"), ledgerOf(paymentId))
        assertInvariantsHold()
    }

    // ---- 완료 기준 9

    @Test
    fun `카드 금액이 0 인 결제의 환불은 요청 안에서 끝난다`() {
        charge(10_000)
        val paymentId = pay(cardAmount = 0, pointAmount = 3_000).paymentId

        val result = cancel(paymentId)

        assertEquals(HttpStatus.OK to "CANCELED", result.status to result.paymentStatus)
        assertEquals(10_000L to 0L, wallet())
        assertEquals(listOf("HOLD", "CAPTURE", "REFUND"), ledgerOf(paymentId))
        assertEquals(0, sideEffects().size)
        assertEquals(0, attempts().size)
        assertInvariantsHold()
    }

    // ---- 완료 기준 10

    @Test
    fun `환불을 동시에 10번 요청해도 PG 취소는 한 번이고 환불 원장은 한 줄이다`() {
        val paymentId = approvedPayment()

        val statuses = runConcurrently(10) { cancel(paymentId).status }.map { it.getOrThrow() }

        assertEquals(List(10) { HttpStatus.ACCEPTED }, statuses)
        assertEquals(1, sideEffects().size)

        runConcurrently(4) { sideEffectWorker.processOnce() }.forEach { it.getOrThrow() }

        assertEquals(PaymentStatus.CANCELED, statusOf(paymentId))
        assertEquals(1, attempts().count { it["operation"] == "CANCEL" })
        assertEquals(listOf("HOLD", "CAPTURE", "REFUND"), ledgerOf(paymentId))
        assertEquals(10_000L to 0L, wallet())

        // 끝난 뒤에 또 요청해도 그대로다.
        assertEquals(HttpStatus.OK to "CANCELED", cancel(paymentId).let { it.status to it.paymentStatus })
        assertEquals(1, sideEffects().size)
        assertInvariantsHold()
    }

    @Test
    fun `포인트만 쓴 결제의 환불을 동시에 10번 요청해도 한 번만 환불된다`() {
        charge(10_000)
        val paymentId = pay(cardAmount = 0, pointAmount = 3_000).paymentId

        val results = runConcurrently(10) { cancel(paymentId) }.map { it.getOrThrow() }

        assertTrue(results.all { it.status == HttpStatus.OK && it.paymentStatus == "CANCELED" }, results.toString())
        assertEquals(10_000L to 0L, wallet())
        assertEquals(listOf("HOLD", "CAPTURE", "REFUND"), ledgerOf(paymentId))
        assertInvariantsHold()
    }

    // ---- 완료 기준 11 (F-7)

    @Test
    fun `PG 취소가 한도까지 실패하면 부수효과는 DEAD 이고 결제는 CANCEL_REQUESTED 로 남는다`() {
        val paymentId = approvedPayment()
        pgScenario(paymentId, *(1..3).map { step(operation = "CANCEL", onCall = it, responseFault = "SERVER_ERROR") }.toTypedArray())
        cancel(paymentId)

        repeat(3) {
            sideEffectWorker.processOnce()
            makeDue("side_effect")
        }

        assertEquals("DEAD" to 3, sideEffects().single().let { it["status"] to it["attempt"] })
        assertEquals(0, sideEffectWorker.claim().size)
        // 시스템이 임의로 승인으로 되돌리거나 포인트만 돌려주지 않는다.
        assertEquals(PaymentStatus.CANCEL_REQUESTED, statusOf(paymentId))
        assertEquals(7_000L to 0L, wallet())
        assertEquals(7_000, pgLedger()["approvedAmount"])
        assertEquals("PENDING", getPayment(paymentId).paymentStatus)
    }

    // ---- 완료 기준 12 (R-4)

    @Test
    fun `실패로 확정한 뒤 PG 승인이 확인되면 결제를 되살리지 않고 PG 취소를 실행한다`() {
        charge(10_000)
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = false))
        val paymentId = pay(cardAmount = 7_000, pointAmount = 3_000).paymentId
        ageBy(paymentId, seconds = 61)
        recovery.recoverOnce()
        assertEquals(PaymentStatus.FAILED, statusOf(paymentId))
        assertEquals(10_000L to 0L, wallet())

        // PG 가 뒤늦게 승인했고 그 콜백이 온다.
        pg.post().uri("/pg/v1/payments")
            .contentType(MediaType.APPLICATION_JSON)
            .header("Idempotency-Key", paymentId.toString())
            .body(mapOf("merchantPaymentId" to paymentId.toString(), "merchantOrderId" to "order-1", "amount" to 7_000))
            .retrieve().toBodilessEntity()
        postCallback(callbackBody(paymentId = paymentId))
        assertEquals(listOf("V4"), checker.checkAll().results.filterNot { it.passed }.map { it.id })

        assertEquals(1, worker.processOnce())

        assertEquals(PaymentStatus.FAILED, statusOf(paymentId))
        assertEquals(listOf("PENDING"), effectStatuses())

        // 같은 승인이 또 확인돼도 부수효과는 하나다.
        postCallback(callbackBody(paymentId = paymentId))
        worker.processOnce()
        assertEquals(1, sideEffects().size)

        assertEquals(1, sideEffectWorker.processOnce())

        assertEquals(PaymentStatus.FAILED, statusOf(paymentId))
        assertEquals(0, pgLedger()["approvedAmount"])
        assertEquals(10_000L to 0L, wallet())
        assertEquals(listOf("HOLD", "RELEASE"), ledgerOf(paymentId))
        assertEquals(listOf("DONE"), effectStatuses())
        assertInvariantsHold()
    }

    // ---- 완료 기준 13 (X-8)

    @Test
    fun `환불 요청과 복구가 같은 결제를 동시에 다뤄도 한쪽만 전이하고 돈이 맞는다`() {
        charge(50_000)
        (1L..5L).forEach { id ->
            pgScenario(id, step(responseFault = "SERVER_ERROR", processBeforeFault = true, callbackDrop = true))
            pay(orderId = "order-$id", cardAmount = 1_000, pointAmount = 3_000)
        }

        // 복구가 UNKNOWN 을 승인으로 바꾸는 것과 환불 요청이 겹친다.
        val cancelStatuses = runConcurrently(6) { index ->
            if (index == 0) recovery.recoverOnce().let { null } else cancel(index.toLong()).status
        }.mapNotNull { it.getOrThrow() }

        // 승인이 먼저 적용된 결제의 환불은 202, 아직 UNKNOWN 이던 결제의 환불은 409 다.
        assertTrue(cancelStatuses.all { it == HttpStatus.ACCEPTED || it == HttpStatus.CONFLICT }, cancelStatuses.toString())
        recovery.recoverOnce()
        sideEffectWorker.processOnce()

        val accepted = cancelStatuses.count { it == HttpStatus.ACCEPTED }
        val statuses = (1L..5L).map { statusOf(it) }
        assertEquals(accepted, statuses.count { it == PaymentStatus.CANCELED })
        assertEquals(5 - accepted, statuses.count { it == PaymentStatus.APPROVED })
        assertEquals(1_000 * (5 - accepted), pgLedger()["approvedAmount"])
        assertEquals(50_000L - 3_000L * (5 - accepted) to 0L, wallet())
        assertInvariantsHold()
    }
}
