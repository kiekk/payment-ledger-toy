package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.payment.PaymentStatus
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals

/** C-9, C-11: 워커가 여럿일 때도 신호 없이 들어온 행을 폴링이 집고, 한 묶음보다 많아도 다음 주기를 기다리지 않고 다 비운다 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    // 이 서버는 콜백을 받지 않는다. 수신함에 직접 넣어 "신호를 잃은 행"을 만든다.
    properties = [
        "ledger.callback.base-url=",
        "ledger.callback.worker.enabled=true",
        "ledger.callback.worker.concurrency=3",
        "ledger.callback.worker.poll-interval=2s",
    ],
)
class CallbackWorkerPoolPollingTest : CallbackTestSupport() {

    @Test
    fun `워커가 3개일 때 신호 없이 들어온 행 30건을 폴링 한 번으로 모두 처리한다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true))
        val paymentId = pay().paymentId
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))

        repeat(30) { inbox.insertIfAbsent("A", "event-$it", null, callbackBody(eventId = "event-$it", paymentId = paymentId)) }

        // 첫 행이 끝난 때부터 다음 주기(2초)가 오기 전에 나머지도 끝나야 한다.
        await(timeoutMs = 5_000) { inboxStatuses().any { it == "DONE" } }
        await(timeoutMs = 1_500) { inboxStatuses() == List(30) { "DONE" } }
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertInvariantsHold()
    }
}
