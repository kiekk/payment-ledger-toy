package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.payment.PaymentStatus
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.transaction.support.TransactionTemplate
import kotlin.test.assertEquals

/**
 * C-9: 워커를 깨우는 신호는 저장이 커밋된 뒤에 나간다.
 * 커밋 전에 깨우면 워커는 아직 보이지 않는 행을 집지 못하고, 그 행은 폴링 주기까지 남는다.
 * 폴링 주기를 1시간으로 두어 신호만 남기고, 이 서버는 PG 의 콜백을 받지 않게 해서 수신함에는 테스트가 넣은 행만 있다.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "ledger.callback.base-url=",
        "ledger.callback.worker.enabled=true",
        "ledger.callback.worker.poll-interval=1h",
    ],
)
class CallbackSignalAfterCommitTest : CallbackTestSupport() {

    @Autowired
    lateinit var intake: CallbackIntake

    @Autowired
    lateinit var transaction: TransactionTemplate

    @Test
    fun `트랜잭션 안에서 받은 콜백도 커밋된 뒤의 신호로 처리한다`() {
        val paymentId = unknownPayment()

        transaction.executeWithoutResult {
            intake.accept("A", "event-1", null, callbackBody(eventId = "event-1", paymentId = paymentId))
            holdUncommitted()
        }

        await(timeoutMs = 3_000) { statusOf(paymentId) == PaymentStatus.APPROVED }
        await(timeoutMs = 3_000) { inboxStatuses() == listOf("DONE") }
        assertInvariantsHold()
    }

    @Test
    fun `커밋 전에 신호를 보내면 워커는 그 행을 보지 못하고 폴링이 올 때까지 남는다`() {
        val paymentId = unknownPayment()

        transaction.executeWithoutResult {
            inbox.insertIfAbsent("A", "event-1", null, callbackBody(eventId = "event-1", paymentId = paymentId))
            worker.signal()
            holdUncommitted()
        }

        // 신호는 이미 쓰였고 폴링은 1시간 뒤다. 커밋된 행을 집을 것이 없다.
        Thread.sleep(SIGNAL_RUN_MS)
        assertEquals(listOf("PENDING"), inboxStatuses())
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))

        // 폴링이 하는 일을 직접 부르면 그제야 처리된다.
        assertEquals(1, worker.processOnce())
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertInvariantsHold()
    }

    /** PG 는 승인했지만 응답을 받지 못한 결제. 콜백이 처리되면 APPROVED 가 된다 */
    private fun unknownPayment(): Long {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true))
        val paymentId = pay().paymentId
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))
        return paymentId
    }

    /** 커밋하지 않은 채로, 신호를 받은 워커가 수신함을 한 번 훑을 시간을 준다 */
    private fun holdUncommitted() = Thread.sleep(SIGNAL_RUN_MS)

    companion object {
        private const val SIGNAL_RUN_MS = 500L
    }
}
