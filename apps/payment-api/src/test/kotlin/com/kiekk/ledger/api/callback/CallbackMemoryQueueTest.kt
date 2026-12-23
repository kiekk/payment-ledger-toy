package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.ServerInstance
import com.kiekk.ledger.api.payment.PaymentStatus
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.http.HttpStatus
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * C-10: 수신함에 저장한 뒤 메모리 큐로 넘겨 처리하는 방식.
 * 큐에 넣지 못했거나 비우지 못한 콜백은 수신함에 남고, 결제는 복구가 확정한다.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "ledger.callback.transport=MEMORY_QUEUE",
        "ledger.callback.worker.backoff-base=200ms",
    ],
)
class CallbackMemoryQueueTest : CallbackTestSupport() {

    @Autowired
    lateinit var context: ApplicationContext

    @Autowired
    lateinit var server: ServerInstance

    @Autowired
    lateinit var workerProperties: CallbackWorkerProperties

    @Test
    fun `콜백을 받으면 수신함에 저장하고 큐의 스레드가 폴링 없이 처리한다`() {
        assertEquals(0, context.getBeansOfType(CallbackPollingScheduler::class.java).size)
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true))

        val paymentId = pay().paymentId

        await { statusOf(paymentId) == PaymentStatus.APPROVED }
        await { inboxStatuses() == listOf("DONE") }
        assertInvariantsHold()
    }

    @Test
    fun `PG 조회가 실패한 콜백은 간격을 두고 큐에 다시 넣어 처리한다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true), step("QUERY", responseFault = "SERVER_ERROR"))

        val paymentId = pay().paymentId

        await { inboxStatuses() == listOf("DONE") }
        assertEquals(2, inboxRows().single()["attempt"])
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertInvariantsHold()
    }

    @Test
    fun `같은 이벤트를 다시 받으면 큐에 또 넣지 않는다`() {
        val queue = stoppedQueue(capacity = 10)
        val intake = MemoryQueueCallbackIntake(inbox, queue)

        repeat(3) { intake.accept("A", "event-1", null, callbackBody(eventId = "event-1")) }

        assertEquals(1, inboxRows().size)
        assertEquals(1, queue.size)
    }

    @Test
    fun `큐가 가득 차도 200 으로 답하고 그 콜백은 수신함에 PENDING 으로 남는다`() {
        val paymentId = unknownPaymentWithoutCallback()
        val queue = stoppedQueue(capacity = 1)
        val intake = MemoryQueueCallbackIntake(inbox, queue)

        // 예외 없이 돌아오면 컨트롤러는 200 을 준다.
        intake.accept("A", "event-1", null, callbackBody(eventId = "event-1", paymentId = paymentId))
        intake.accept("A", "event-2", null, callbackBody(eventId = "event-2", paymentId = paymentId))

        assertEquals(1, queue.size)
        assertEquals(listOf("PENDING", "PENDING"), inboxStatuses())

        // 큐에 든 것만 처리되고, 넣지 못한 것은 아무도 집지 않는다.
        queue.start()
        await { inboxStatuses() == listOf("DONE", "PENDING") }
        assertEquals(0, queue.shutdown())
        assertEquals(listOf("DONE", "PENDING"), inboxStatuses())
    }

    @Test
    fun `정상 종료에서는 큐에 남은 것을 비우고 내려간다`() {
        val paymentId = unknownPaymentWithoutCallback()
        val queue = stoppedQueue(capacity = 10, drainTimeout = Duration.ofSeconds(10))
        val intake = MemoryQueueCallbackIntake(inbox, queue)
        repeat(5) { intake.accept("A", "event-$it", null, callbackBody(eventId = "event-$it", paymentId = paymentId)) }

        queue.start()
        val left = queue.shutdown()

        assertEquals(0, left)
        assertEquals(List(5) { "DONE" }, inboxStatuses())
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertInvariantsHold()
    }

    @Test
    fun `종료 시간 안에 비우지 못한 콜백은 수를 남기고 수신함에 PENDING 으로 둔다`() {
        val paymentId = unknownPaymentWithoutCallback()
        val queue = stoppedQueue(capacity = 10, drainTimeout = Duration.ZERO)
        val intake = MemoryQueueCallbackIntake(inbox, queue)
        repeat(5) { intake.accept("A", "event-$it", null, callbackBody(eventId = "event-$it", paymentId = paymentId)) }

        val left = queue.shutdown()

        assertEquals(5, left)
        assertEquals(List(5) { "PENDING" }, inboxStatuses())
        // 내려간 뒤에는 받아도 큐에 넣지 않는다.
        assertFalse(queue.offer(1))

        // 남은 콜백은 아무도 처리하지 않는다. 결제는 복구가 PG 조회로 확정한다.
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))
        assertEquals(1, recovery.recoverOnce())
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertEquals(List(5) { "PENDING" }, inboxStatuses())
        assertInvariantsHold()
    }

    @Test
    fun `수신 API 로 받은 콜백도 큐가 처리한다`() {
        val paymentId = unknownPaymentWithoutCallback()

        assertEquals(HttpStatus.OK, postCallback(callbackBody(eventId = "event-1", paymentId = paymentId)))

        await { inboxStatuses() == listOf("DONE") }
        assertTrue(statusOf(paymentId) == PaymentStatus.APPROVED)
    }

    /** 스레드를 아직 띄우지 않은 큐. 테스트가 넣고 비우는 때를 정한다 */
    private fun stoppedQueue(capacity: Int, drainTimeout: Duration = Duration.ofSeconds(5)) = CallbackMemoryQueue(
        inbox, worker, server, workerProperties,
        CallbackMemoryQueueProperties(capacity = capacity, workers = 1, drainTimeout = drainTimeout),
    )

    /** PG 는 승인했지만 응답을 받지 못한 결제. PG 가 보낸 콜백은 유실시켜 수신함을 비워 둔다 */
    private fun unknownPaymentWithoutCallback(): Long {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true, callbackDrop = true))
        val paymentId = pay().paymentId
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))
        return paymentId
    }
}
