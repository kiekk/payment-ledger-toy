package com.kiekk.ledger.api.payment

import com.kiekk.ledger.testing.runConcurrently
import com.zaxxer.hikari.HikariDataSource
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpStatus
import java.util.concurrent.CompletableFuture
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 완료 기준 8: PG 호출은 DB 트랜잭션 밖에서 한다 (Q-1).
 * 커넥션 풀을 2개로 줄이고 느린 PG 호출 5건을 동시에 보낸다.
 * 트랜잭션 안에서 PG 를 불렀다면 커넥션 2개가 PG 응답을 기다리는 동안 잡혀 있어 다른 요청이 줄을 선다.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    // 콜백을 받지 않는다. 콜백 저장이 커넥션을 잠깐 쓰면 "쥐고 있는 커넥션 0"을 잴 수 없다.
    properties = ["spring.datasource.hikari.maximum-pool-size=2", "ledger.pg.read-timeout=5s", "ledger.callback.base-url="],
)
class PgCallOutsideTransactionTest : PaymentTestSupport() {

    @Autowired
    lateinit var dataSource: DataSource

    @Test
    fun `느린 PG 호출이 풀 크기보다 많이 진행 중이어도 DB 커넥션을 쥐고 있지 않는다`() {
        (1L..5L).forEach { pgScenario(it, step(responseDelayMs = 1_500)) }
        val pool = dataSource.unwrap(HikariDataSource::class.java).hikariPoolMXBean

        val payments = CompletableFuture.supplyAsync {
            runConcurrently(5) { index -> pay(orderId = "order-$index") }.map { it.getOrThrow() }
        }
        // 다섯 건 모두 PG 응답을 기다리는 중이다.
        Thread.sleep(700)

        assertEquals(0, pool.activeConnections)
        assertEquals(0, pool.threadsAwaitingConnection)
        val startedAt = System.currentTimeMillis()
        assertEquals(HttpStatus.NOT_FOUND, getPayment(999).status)
        val elapsed = System.currentTimeMillis() - startedAt
        assertTrue(elapsed < 500, "DB 를 쓰는 다른 요청이 ${elapsed}ms 걸렸다")

        val results = payments.get()
        assertTrue(results.all { it.paymentStatus == "APPROVED" }, results.toString())
        assertInvariantsHold()
    }
}
