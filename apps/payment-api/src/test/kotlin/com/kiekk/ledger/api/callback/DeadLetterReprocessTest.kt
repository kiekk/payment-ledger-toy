package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.payment.PaymentStatus
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * 포기한 건(DEAD)의 재처리. 재처리 도구는 없고, 운영자가 행의 상태와 시도 횟수를 되돌리는 것을 가정한다.
 * 되살린 행은 평소의 선점 규칙(리스, 선점 토큰)과 적용 함수를 그대로 탄다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DeadLetterReprocessTest : CallbackTestSupport() {

    /** 운영자가 손으로 할 일: 포기한 행을 다시 대기 상태로 돌린다 */
    private fun revive(table: String) {
        val revived = jdbc.sql(
            "UPDATE $table SET status = 'PENDING', attempt = 0, next_attempt_at = NULL, last_error = NULL WHERE status = 'DEAD'",
        ).update()
        assertEquals(1, revived)
    }

    /** PG 는 승인했고 결제는 UNKNOWN 이며, 그 콜백은 PG 조회가 한도(3번)까지 실패해 DEAD 가 된 상태 */
    private fun unknownPaymentWithDeadCallback(): Long {
        pgScenario(
            1,
            step(responseFault = "TIMEOUT", processBeforeFault = true),
            *(1..3).map { step(operation = "QUERY", onCall = it, responseFault = "SERVER_ERROR") }.toTypedArray(),
        )
        val paymentId = pay(cardAmount = 7_000).paymentId
        pgMock.awaitCallbacksDelivered()
        repeat(3) {
            worker.processOnce()
            makeDue()
        }
        assertEquals("DEAD", inboxRows().single()["status"])
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))
        return paymentId
    }

    @Test
    fun `DEAD 가 된 콜백의 상태와 시도 횟수를 되돌리면 워커가 다시 집어 결제를 확정한다`() {
        val paymentId = unknownPaymentWithDeadCallback()
        assertEquals(0, worker.claim().size)

        revive("pg_callback_inbox")

        assertEquals(1, worker.processOnce())
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertEquals("DONE" to 1, inboxRows().single().let { it["status"] to it["attempt"] })
        assertInvariantsHold()
    }

    @Test
    fun `되살린 콜백을 집은 워커가 처리 중에 죽으면 리스가 지난 뒤 다른 워커가 끝낸다`() {
        val paymentId = unknownPaymentWithDeadCallback()
        revive("pg_callback_inbox")

        // 집기만 하고 죽었다. 행은 PROCESSING 으로 남고, 리스가 남은 동안에는 아무도 집지 못한다.
        val died = worker.claim().single()
        assertEquals("PROCESSING", inboxRows().single()["status"])
        assertEquals(0, worker.claim().size)
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))

        expireLeases()
        assertEquals(1, worker.processOnce())
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertEquals("DONE" to 2, inboxRows().single().let { it["status"] to it["attempt"] })

        // 죽은 줄 알았던 워커가 뒤늦게 돌아와도 아무것도 바꾸지 못한다.
        assertFalse(worker.process(died))
        assertEquals(listOf("DONE"), inboxStatuses())
        assertInvariantsHold()
    }

    @Test
    fun `복구가 이미 확정한 결제의 콜백을 되살려도 결과가 같다`() {
        val paymentId = unknownPaymentWithDeadCallback()
        recovery.recoverOnce()
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))

        revive("pg_callback_inbox")

        assertEquals(1, worker.processOnce())
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertEquals(listOf("DONE"), inboxStatuses())
        assertInvariantsHold()
    }

    @Test
    fun `DEAD 가 된 PG 취소를 되살리면 환불이 끝나고 포인트는 한 번만 돌아온다`() {
        charge(10_000)
        val paymentId = pay(cardAmount = 7_000, pointAmount = 3_000).paymentId
        pgScenario(paymentId, *(1..3).map { step(operation = "CANCEL", onCall = it, responseFault = "SERVER_ERROR") }.toTypedArray())
        cancel(paymentId)
        repeat(3) {
            sideEffectWorker.processOnce()
            makeDue("side_effect")
        }
        assertEquals("DEAD", sideEffects().single()["status"])
        assertEquals(PaymentStatus.CANCEL_REQUESTED, statusOf(paymentId))
        assertEquals(7_000L to 0L, wallet())

        revive("side_effect")

        assertEquals(1, sideEffectWorker.processOnce())
        assertEquals(PaymentStatus.CANCELED, statusOf(paymentId))
        assertEquals(10_000L to 0L, wallet())
        assertEquals(0, pgLedger()["approvedAmount"])
        assertEquals(listOf("HOLD", "CAPTURE", "REFUND"), ledgerOf(paymentId))
        assertEquals("DONE", sideEffects().single()["status"])
        assertInvariantsHold()
    }
}
