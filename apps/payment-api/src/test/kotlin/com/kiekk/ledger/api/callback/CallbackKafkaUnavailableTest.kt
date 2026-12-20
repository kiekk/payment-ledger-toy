package com.kiekk.ledger.api.callback

import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 9단계 완료 기준 2: 브로커에 넣지 못하면 PG 에 5xx 를 준다. PG 가 다시 보낸다 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "ledger.callback.transport=KAFKA",
        // 아무도 듣지 않는 포트
        "spring.kafka.bootstrap-servers=localhost:1",
        "spring.kafka.listener.auto-startup=false",
        "spring.kafka.admin.operation-timeout=1s",
        "spring.kafka.producer.properties.max.block.ms=500",
        "ledger.callback.kafka.send-timeout=1s",
    ],
)
class CallbackKafkaUnavailableTest : CallbackTestSupport() {

    @Test
    fun `브로커에 넣지 못하면 5xx 로 답하고 아무것도 남기지 않는다`() {
        val status = postCallback(callbackBody())

        assertTrue(status.is5xxServerError, "응답: $status")
        assertEquals(emptyList(), inboxRows())
    }
}
