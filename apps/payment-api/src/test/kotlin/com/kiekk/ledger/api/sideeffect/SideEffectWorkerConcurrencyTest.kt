package com.kiekk.ledger.api.sideeffect

import com.kiekk.ledger.api.callback.CallbackTestSupport
import com.kiekk.ledger.api.payment.PaymentStatus
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import kotlin.concurrent.thread
import kotlin.test.assertEquals

/** F-9: 부수효과 워커가 여럿이면 한 건의 PG 호출이 늦어져도 다른 스레드가 다음 행을 처리한다 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["ledger.side-effect.worker.concurrency=3", "ledger.pg.read-timeout=5s"],
)
class SideEffectWorkerConcurrencyTest : CallbackTestSupport() {

    @Test
    fun `첫 환불의 PG 조회가 늦어지는 동안 나머지 환불을 모두 처리한다`() {
        // 첫 결제의 조회만 2.5초 걸린다.
        pgScenario(1, step("QUERY", onCall = 1, responseDelayMs = 2_500))
        val paymentIds = (1..6).map { pay(orderId = "order-$it").paymentId }
        paymentIds.forEach { cancel(it) }

        val processing = thread { sideEffectWorker.processOnce() }

        await(timeoutMs = 2_000) { sideEffects().count { it["status"] == "DONE" } == 5 }
        assertEquals("PROCESSING", sideEffects().first()["status"])

        processing.join()
        paymentIds.forEach { assertEquals(PaymentStatus.CANCELED, statusOf(it)) }
        assertInvariantsHold()
    }
}
