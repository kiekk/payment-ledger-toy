package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.payment.PaymentStatus
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** C-4: 워커 수(`concurrency`)를 늘리면 선점한 묶음을 동시에 처리한다 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["ledger.callback.worker.concurrency=3"],
)
class CallbackWorkerConcurrencyTest : CallbackTestSupport() {

    @Test
    fun `선점한 콜백 3건을 동시에 처리한다`() {
        // PG 조회 한 번이 300ms 걸린다. 하나씩 처리하면 900ms 를 넘는다.
        pgScenario(
            1,
            step(responseFault = "TIMEOUT", processBeforeFault = true, callbackDrop = true),
            step("QUERY", onCall = 1, responseDelayMs = 300),
            step("QUERY", onCall = 2, responseDelayMs = 300),
            step("QUERY", onCall = 3, responseDelayMs = 300),
        )
        val paymentId = pay().paymentId
        repeat(3) { inbox.insertIfAbsent("A", "event-$it", null, callbackBody(eventId = "event-$it", paymentId = paymentId)) }

        val startedAt = System.nanoTime()
        val done = worker.processOnce()
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000

        assertEquals(3, done)
        assertTrue(elapsedMs < 800, "elapsedMs=$elapsedMs")
        assertEquals(listOf("DONE", "DONE", "DONE"), inboxStatuses())
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertInvariantsHold()
    }
}
