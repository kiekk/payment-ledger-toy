package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.payment.PaymentStatus
import com.kiekk.ledger.api.sideeffect.SideEffectPollingScheduler
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * C-9, F-9: 폴링은 워커를 깨우기만 하고 바로 돌아온다.
 * 주기 작업은 스레드 하나를 같이 쓰므로, 폴링이 처리가 끝나기를 기다리면 그동안 복구가 돌지 못한다.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    // 콜백을 받지 않고, 폴링은 테스트가 직접 부른다.
    properties = [
        "ledger.callback.base-url=",
        "ledger.pg.read-timeout=5s",
        "ledger.callback.worker.enabled=true",
        "ledger.callback.worker.poll-interval=1h",
        "ledger.side-effect.worker.enabled=true",
        "ledger.side-effect.worker.poll-interval=1h",
    ],
)
class PollingDoesNotBlockTest : CallbackTestSupport() {

    @Autowired
    lateinit var callbackPolling: CallbackPollingScheduler

    @Autowired
    lateinit var sideEffectPolling: SideEffectPollingScheduler

    private fun elapsedMs(block: () -> Unit): Long {
        val startedAt = System.nanoTime()
        block()
        return (System.nanoTime() - startedAt) / 1_000_000
    }

    @Test
    fun `콜백 처리의 PG 조회가 2초 걸려도 폴링은 바로 돌아온다`() {
        pgScenario(
            1,
            step(responseFault = "TIMEOUT", processBeforeFault = true),
            step("QUERY", onCall = 1, responseDelayMs = 2_000),
        )
        val paymentId = pay().paymentId
        inbox.insertIfAbsent("A", "event-1", null, callbackBody(eventId = "event-1", paymentId = paymentId))

        val elapsed = elapsedMs { callbackPolling.run() }

        assertTrue(elapsed < 500, "elapsedMs=$elapsed")
        await(timeoutMs = 5_000) { inboxStatuses() == listOf("DONE") }
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertInvariantsHold()
    }

    @Test
    fun `환불의 PG 조회가 2초 걸려도 폴링은 바로 돌아온다`() {
        pgScenario(1, step("QUERY", onCall = 1, responseDelayMs = 2_000))
        val paymentId = pay().paymentId
        cancel(paymentId)

        val elapsed = elapsedMs { sideEffectPolling.run() }

        assertTrue(elapsed < 500, "elapsedMs=$elapsed")
        await(timeoutMs = 5_000) { statusOf(paymentId) == PaymentStatus.CANCELED }
        assertInvariantsHold()
    }
}
