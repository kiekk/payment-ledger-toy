package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.payment.PaymentStatus
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals

/** 완료 기준 8 (C-9): 수신 직후의 신호로 처리한다. 폴링 주기를 1시간으로 두어 신호만 남긴다 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["ledger.callback.worker.enabled=true", "ledger.callback.worker.poll-interval=1h"],
)
class CallbackSignalTest : CallbackTestSupport() {

    @Test
    fun `콜백을 받으면 폴링을 기다리지 않고 바로 처리한다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true))

        val paymentId = pay().paymentId

        await(timeoutMs = 3_000) { statusOf(paymentId) == PaymentStatus.APPROVED }
        await(timeoutMs = 3_000) { inboxStatuses() == listOf("DONE") }
        assertInvariantsHold()
    }
}
