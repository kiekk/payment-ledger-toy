package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.payment.PaymentStatus
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals

/** 완료 기준 8 (C-9): 신호가 없어도 폴링이 집는다 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    // 이 서버는 콜백을 받지 않는다. 수신함에 직접 넣어 "신호를 잃은 행"을 만든다.
    properties = [
        "ledger.callback.base-url=",
        "ledger.callback.worker.enabled=true",
        "ledger.callback.worker.poll-interval=200ms",
    ],
)
class CallbackPollingTest : CallbackTestSupport() {

    @Test
    fun `신호 없이 수신함에 들어온 행을 폴링이 처리한다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true))
        val paymentId = pay().paymentId
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))
        assertEquals(0, inboxRows().size)

        inbox.insertIfAbsent("A", "event-1", null, callbackBody(eventId = "event-1", paymentId = paymentId))

        await(timeoutMs = 3_000) { statusOf(paymentId) == PaymentStatus.APPROVED }
        await(timeoutMs = 3_000) { inboxStatuses() == listOf("DONE") }
    }
}
