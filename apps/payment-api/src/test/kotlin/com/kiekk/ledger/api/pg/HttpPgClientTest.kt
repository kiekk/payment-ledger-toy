package com.kiekk.ledger.api.pg

import org.junit.jupiter.api.Test
import java.net.ServerSocket
import java.time.Duration
import kotlin.test.assertIs

/** 완료 기준 3: 연결조차 되지 않아도 실패가 아니라 "모름"이다 */
class HttpPgClientTest {

    private val closedPort = ServerSocket(0).use { it.localPort }
    private val client = HttpPgClient(
        vendor = "A",
        baseUrl = "http://localhost:$closedPort",
        connectTimeout = Duration.ofMillis(300),
        readTimeout = Duration.ofMillis(300),
    )

    @Test
    fun `연결에 실패하면 승인 결과는 모름이다`() {
        assertIs<PgApproveResult.Unknown>(client.approve(paymentId = 1, orderId = "order-1", amount = 1_000))
    }

    @Test
    fun `연결에 실패하면 조회 결과는 기록 없음이 아니라 모름이다`() {
        assertIs<PgQueryResult.Unknown>(client.query(paymentId = 1))
    }
}
