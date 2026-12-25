package com.kiekk.ledger.api

import com.kiekk.ledger.api.callback.CallbackWorker
import com.kiekk.ledger.api.payment.PaymentStatus
import com.kiekk.ledger.api.payment.PaymentTestSupport
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import kotlin.concurrent.thread
import kotlin.test.assertEquals

/** 8단계: 종료 신호를 받으면 새 선점을 멈추고, 하던 건은 끝내고, 나머지는 돌려놓는다 (Q-3) */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    // 선점해 두고 아직 처리하지 않은 행은 워커가 하나일 때(묶음 선점)만 생긴다. 워커가 여럿이면 한 건씩 선점한다.
    properties = ["ledger.callback.worker.concurrency=1"],
)
class GracefulShutdownTest : PaymentTestSupport() {

    @Autowired
    lateinit var server: ServerInstance

    @Autowired
    lateinit var callbackWorker: CallbackWorker

    @AfterEach
    fun resume() {
        server.stopping = false
    }

    private fun inbox(): List<Pair<Any?, Any?>> =
        jdbc.sql("SELECT status, attempt FROM pg_callback_inbox ORDER BY id").query().listOfRows().map { it["status"] to it["attempt"] }

    /** PG 는 승인했는데 응답을 못 받은 결제 [count] 건. 승인 콜백은 수신함에 들어와 있다 */
    private fun unknownPaymentsWithCallbacks(count: Int) {
        (1L..count).forEach { id ->
            pgScenario(id, step(responseFault = "TIMEOUT", processBeforeFault = true), step(operation = "QUERY", responseDelayMs = if (id == 1L) 300 else 0))
            pay(orderId = "order-$id")
        }
        pgMock.awaitCallbacksDelivered()
        assertEquals(count, inbox().size)
    }

    @Test
    fun `종료가 시작되면 워커와 복구는 새로 집지 않는다`() {
        unknownPaymentsWithCallbacks(2)
        val paymentId = pay(orderId = "order-9").paymentId
        cancel(paymentId)
        server.stopping = true

        assertEquals(0, callbackWorker.processOnce())
        assertEquals(0, sideEffectWorker.processOnce())
        assertEquals(0, recovery.recoverOnce())

        assertEquals(listOf("PENDING" to 0, "PENDING" to 0), inbox().take(2))
        assertEquals("PENDING" to 0, sideEffects().single().let { it["status"] to it["attempt"] })
        assertEquals(emptyList(), attempts().filter { it["caller"] != "REQUEST" })
    }

    @Test
    fun `처리 도중에 종료가 시작되면 하던 건은 끝내고 나머지 선점은 돌려놓는다`() {
        unknownPaymentsWithCallbacks(3)
        // 첫 콜백의 PG 조회(0.3초)가 도는 동안 종료 신호가 온다.
        val signal = thread {
            Thread.sleep(100)
            server.stopping = true
        }

        val done = callbackWorker.processOnce()
        signal.join()

        assertEquals(1, done)
        assertEquals(PaymentStatus.APPROVED, statusOf(1))
        // 나머지는 시도 횟수를 쓰지 않고 바로 다시 집을 수 있는 상태로 돌아갔다.
        assertEquals(listOf("DONE" to 1, "RETRY" to 0, "RETRY" to 0), inbox())
        assertEquals(listOf(PaymentStatus.UNKNOWN, PaymentStatus.UNKNOWN), listOf(statusOf(2), statusOf(3)))

        // 다른 서버(여기서는 다시 켠 같은 워커)가 기다리지 않고 이어받는다.
        server.stopping = false
        assertEquals(2, callbackWorker.processOnce())
        assertInvariantsHold()
    }
}
