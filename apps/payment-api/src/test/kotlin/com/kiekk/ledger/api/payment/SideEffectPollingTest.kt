package com.kiekk.ledger.api.payment

import com.kiekk.ledger.api.callback.CallbackTestSupport
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals

/** 워커를 켜 두면 환불 요청이 손대지 않아도 끝난다 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["ledger.side-effect.worker.enabled=true", "ledger.side-effect.worker.poll-interval=200ms"],
)
class SideEffectPollingTest : CallbackTestSupport() {

    @Test
    fun `환불을 요청하면 폴링이 PG 취소를 실행하고 포인트를 환불한다`() {
        charge(10_000)
        val paymentId = pay(cardAmount = 7_000, pointAmount = 3_000).paymentId

        cancel(paymentId)

        await(timeoutMs = 3_000) { statusOf(paymentId) == PaymentStatus.CANCELED }
        assertEquals(10_000L to 0L, wallet())
        assertInvariantsHold()
    }
}
