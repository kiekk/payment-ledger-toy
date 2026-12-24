package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.payment.PaymentStatus
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import kotlin.concurrent.thread
import kotlin.test.assertEquals

/** C-11: 워커가 여럿이면 각자 하나씩 선점한다. 느린 한 건이 다른 스레드를 세우지 않는다 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["ledger.callback.worker.concurrency=3", "ledger.pg.read-timeout=5s"],
)
class CallbackWorkerDrainTest : CallbackTestSupport() {

    @Test
    fun `PG 조회가 늦어지는 콜백이 끝나기 전에 나머지 콜백을 모두 처리한다`() {
        // 첫 조회만 2.5초 걸린다. 콜백은 한 묶음(20건)보다 많다.
        pgScenario(
            1,
            step(responseFault = "TIMEOUT", processBeforeFault = true, callbackDrop = true),
            step("QUERY", onCall = 1, responseDelayMs = 2_500),
        )
        val paymentId = pay().paymentId
        repeat(24) { inbox.insertIfAbsent("A", "event-$it", null, callbackBody(eventId = "event-$it", paymentId = paymentId)) }

        val processing = thread { worker.processOnce() }

        await(timeoutMs = 2_000) { inboxStatuses().count { it == "DONE" } == 23 }
        assertEquals(1, inboxStatuses().count { it == "PROCESSING" })

        processing.join()
        assertEquals(List(24) { "DONE" }, inboxStatuses())
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertInvariantsHold()
    }
}
