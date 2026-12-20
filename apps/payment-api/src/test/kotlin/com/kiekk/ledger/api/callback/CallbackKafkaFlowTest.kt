package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.payment.PaymentStatus
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals

/** 9단계 완료 기준 2, 3: 리스너를 켠 경로. PG 의 콜백이 Kafka 를 거쳐 결제를 확정한다 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["ledger.callback.transport=KAFKA", "ledger.callback.kafka.topic-prefix=flow-test"],
)
class CallbackKafkaFlowTest : CallbackKafkaTestSupport() {

    @Test
    fun `처리한 뒤 타임아웃으로 UNKNOWN 이 된 결제를 복구 없이 Kafka 로 받은 콜백만으로 APPROVED 로 확정한다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true))

        val paymentId = pay().paymentId

        await(timeoutMs = 20_000) { statusOf(paymentId) == PaymentStatus.APPROVED }
        assertEquals(emptyList(), inboxRows())
        assertInvariantsHold()
    }

    @Test
    fun `PG 가 같은 콜백을 세 번 보내도 승인은 한 번이다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true, callbackCopies = 3))

        val paymentId = pay().paymentId

        await(timeoutMs = 20_000) { attempts().count { it["caller"] == "CALLBACK" } == 3 }
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertInvariantsHold()
    }
}
