package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.payment.PaymentStatus
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals

/** C-11: 워커가 하나일 때도 한 묶음보다 많이 밀려 있으면 선점할 행이 없을 때까지 처리한다 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["ledger.callback.worker.concurrency=1"],
)
class CallbackWorkerSingleDrainTest : CallbackTestSupport() {

    @Test
    fun `콜백 25건이 밀려 있으면 한 번에 받은 순서대로 모두 처리한다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true, callbackDrop = true))
        val paymentId = pay().paymentId
        repeat(25) { inbox.insertIfAbsent("A", "event-$it", null, callbackBody(eventId = "event-$it", paymentId = paymentId)) }

        val done = worker.processOnce()

        assertEquals(25, done)
        assertEquals(List(25) { "DONE" }, inboxStatuses())
        // 한 스레드가 순서대로 처리했다.
        val processedOrder = jdbc.sql("SELECT id FROM pg_callback_inbox ORDER BY processed_at, id").query().listOfRows().map { it["id"] as Long }
        assertEquals(processedOrder.sorted(), processedOrder)
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertInvariantsHold()
    }
}
