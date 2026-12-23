package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.payment.PaymentStatus
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals

/**
 * M-12, R-1: PG 가 재전송을 모두 쓰도록 콜백이 닿지 않아도 복구가 결제를 확정한다.
 * 콜백 주소를 아무도 듣지 않는 포트로 주어 PG 의 전송이 전부 연결 실패로 끝나게 한다.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["ledger.callback.base-url=http://localhost:1"],
)
class CallbackRedeliveryExhaustedTest : CallbackTestSupport() {

    @Test
    fun `PG 의 재전송이 모두 실패해 콜백을 끝내 받지 못해도 복구가 결제를 확정한다`() {
        pgCallbackRetry(maxRetries = 2, intervalMs = 100)
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true))

        val paymentId = pay().paymentId
        // PG 가 첫 전송과 재전송 2번을 모두 끝낼 때까지 기다린다.
        pgMock.awaitCallbacksDelivered()

        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))
        assertEquals(0, inboxRows().size)
        assertEquals(0, worker.processOnce())

        assertEquals(1, recovery.recoverOnce())
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertInvariantsHold()
    }
}
