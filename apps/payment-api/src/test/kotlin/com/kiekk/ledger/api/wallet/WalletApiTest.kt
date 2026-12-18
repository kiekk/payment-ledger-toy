package com.kiekk.ledger.api.wallet

import com.kiekk.ledger.api.invariant.InvariantChecker
import com.kiekk.ledger.testing.DatabaseCleaner
import com.kiekk.ledger.testing.PostgresTestcontainersConfiguration
import com.kiekk.ledger.testing.runConcurrently
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestClient
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 완료 기준 1~4: 충전과 조회 */
@Import(PostgresTestcontainersConfiguration::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WalletApiTest {

    @Value("\${local.server.port}")
    var port: Int = 0

    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var checker: InvariantChecker

    private val client: RestClient by lazy { RestClient.create("http://localhost:$port") }

    @BeforeEach
    fun clean() {
        DatabaseCleaner.truncateAll(jdbc)
    }

    private fun charge(memberId: Long, amount: Long, idempotencyKey: String?): Map<*, *> =
        client.post().uri("/api/v1/wallets/charge")
            .contentType(MediaType.APPLICATION_JSON)
            .header("X-Member-Id", memberId.toString())
            .headers { headers -> idempotencyKey?.let { headers.set("Idempotency-Key", it) } }
            .body(mapOf("amount" to amount))
            .retrieve().body(Map::class.java)!!

    private fun me(memberId: Long): Map<*, *> =
        client.get().uri("/api/v1/wallets/me").header("X-Member-Id", memberId.toString())
            .retrieve().body(Map::class.java)!!

    private fun count(table: String): Long = jdbc.sql("SELECT count(*) FROM $table").query(Long::class.java).single()

    @Test
    fun `충전하면 잔액이 늘고 원장에 CHARGE 한 줄이 남는다`() {
        val response = charge(memberId = 1, amount = 5_000, idempotencyKey = "key-1")

        assertEquals(mapOf("memberId" to 1, "balance" to 5_000, "held" to 0), response)
        val ledger = jdbc.sql("SELECT entry_type, balance_delta, held_delta, ref_type, ref_id FROM wallet_ledger")
            .query().singleRow()
        assertEquals(
            mapOf(
                "entry_type" to "CHARGE", "balance_delta" to 5_000L, "held_delta" to 0L,
                "ref_type" to "CHARGE_KEY", "ref_id" to "key-1",
            ),
            ledger,
        )
        assertTrue(checker.checkAll().passed)
    }

    @Test
    fun `멱등 키가 다르면 충전이 쌓인다`() {
        charge(1, 5_000, "key-1")

        assertEquals(8_000, charge(1, 3_000, "key-2")["balance"])
        assertEquals(2, count("wallet_ledger"))
    }

    @Test
    fun `금액이 0 이하면 400 이고 아무것도 바뀌지 않는다`() {
        listOf(0L, -100L).forEach { amount ->
            val e = assertThrows<HttpClientErrorException> { charge(1, amount, "key-$amount") }
            assertEquals(HttpStatus.BAD_REQUEST, e.statusCode)
        }

        assertEquals(0, count("wallet"))
        assertEquals(0, count("wallet_ledger"))
    }

    @Test
    fun `멱등 키가 없으면 400 이다`() {
        val e = assertThrows<HttpClientErrorException> { charge(1, 1_000, idempotencyKey = null) }

        assertEquals(HttpStatus.BAD_REQUEST, e.statusCode)
        assertEquals(0, count("wallet"))
    }

    @Test
    fun `지갑이 없는 회원이 동시에 10번 충전해도 지갑은 1개다`() {
        val results = runConcurrently(10) { index -> charge(1, 1_000, "key-$index") }

        assertTrue(results.all { it.isSuccess }, results.mapNotNull { it.exceptionOrNull() }.toString())
        assertEquals(1, count("wallet"))
        assertEquals(10_000, me(1)["balance"])
        assertTrue(checker.checkAll().passed)
    }

    @Test
    fun `같은 멱등 키로 동시에 10번 충전해도 충전은 1번이고 응답은 모두 같다`() {
        val results = runConcurrently(10) { charge(1, 1_000, "same-key") }

        assertTrue(results.all { it.isSuccess }, results.mapNotNull { it.exceptionOrNull() }.toString())
        assertEquals(setOf(1_000), results.map { it.getOrThrow()["balance"] }.toSet())
        assertEquals(1_000, me(1)["balance"])
        assertEquals(1, count("wallet_ledger"))
        assertTrue(checker.checkAll().passed)
    }

    @Test
    fun `같은 멱등 키라도 회원이 다르면 따로 충전된다`() {
        charge(1, 1_000, "same-key")
        charge(2, 2_000, "same-key")

        assertEquals(1_000, me(1)["balance"])
        assertEquals(2_000, me(2)["balance"])
    }

    @Test
    fun `조회는 잔액과 보류 금액을 돌려준다`() {
        charge(1, 5_000, "key-1")
        jdbc.sql("UPDATE wallet SET balance = 3000, held = 2000 WHERE member_id = 1").update()

        assertEquals(mapOf("memberId" to 1, "balance" to 3_000, "held" to 2_000), me(1))
    }

    @Test
    fun `지갑이 없으면 조회는 404 다`() {
        val e = assertThrows<HttpClientErrorException> { me(99) }

        assertEquals(HttpStatus.NOT_FOUND, e.statusCode)
    }
}
