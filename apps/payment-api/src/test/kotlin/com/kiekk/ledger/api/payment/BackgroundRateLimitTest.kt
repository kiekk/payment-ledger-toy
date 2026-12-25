package com.kiekk.ledger.api.payment

import com.kiekk.ledger.api.callback.CallbackTestSupport
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** S-17: 워커의 PG 호출은 벤더별 속도 제한을 받고, 회원 요청은 받지 않는다 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    // 초당 5번이면 호출 사이가 200ms 다.
    properties = ["ledger.pg.background-rate-limit=5"],
)
class BackgroundRateLimitTest : CallbackTestSupport() {

    private fun elapsedMs(block: () -> Unit): Long {
        val startedAt = System.nanoTime()
        block()
        return (System.nanoTime() - startedAt) / 1_000_000
    }

    @Test
    fun `승인 요청 8건은 기다리지 않고, 그 콜백 8건을 처리하는 PG 조회는 200ms 간격으로 나간다`() {
        val approving = elapsedMs { (1..8).forEach { pay(orderId = "order-$it") } }
        pgMock.awaitCallbacksDelivered()
        assertEquals(8, inboxRows().size)

        val processing = elapsedMs { assertEquals(8, worker.processOnce()) }

        // 제한을 받았다면 8건에 1.4초(간격 7번)가 넘게 걸린다.
        assertTrue(approving < 1_200, "approvingMs=$approving")
        assertTrue(processing >= 1_300, "processingMs=$processing")
        assertInvariantsHold()
    }
}
