package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.payment.PaymentStatus
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals

/** C-3, M-12: 수신이 실패하는 동안 PG 가 다시 보낸 콜백으로 결제를 확정한다 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CallbackRedeliveryTest : CallbackTestSupport() {

    @Test
    fun `저장에 실패해 5xx 로 답한 콜백을 PG 가 다시 보내면 그 콜백으로 결제를 확정한다`() {
        pgCallbackRetry(maxRetries = 50, intervalMs = 100)
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true))

        // 수신함에 저장하지 못하는 동안 결제하고 콜백을 받는다. PG 의 첫 전송은 이 구간에 온다.
        jdbc.sql("ALTER TABLE pg_callback_inbox RENAME TO pg_callback_inbox_broken").update()
        val paymentId = try {
            pay().paymentId.also { Thread.sleep(300) }
        } finally {
            jdbc.sql("ALTER TABLE pg_callback_inbox_broken RENAME TO pg_callback_inbox").update()
        }
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))

        pgMock.awaitCallbacksDelivered()

        assertEquals(listOf("PENDING"), inboxStatuses())
        assertEquals(1, worker.processOnce())
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertInvariantsHold()
    }
}
