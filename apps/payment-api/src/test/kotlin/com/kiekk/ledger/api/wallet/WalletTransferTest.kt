package com.kiekk.ledger.api.wallet

import com.kiekk.ledger.api.invariant.Invariants
import com.kiekk.ledger.api.payment.PaymentTestSupport
import com.kiekk.ledger.testing.runConcurrently
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.web.client.RestClient
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** W-8~W-11, X-14~X-16, V10: 지갑 간 송금 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WalletTransferTest : PaymentTestSupport() {

    private val client: RestClient by lazy { RestClient.create("http://localhost:$port") }

    /** 응답 상태와 본문 */
    private fun transfer(from: Long, to: Long, amount: Long, key: String? = "transfer-$from-$to-$amount"): Pair<Int, Map<*, *>?> =
        client.post().uri("/api/v1/wallets/transfer")
            .contentType(MediaType.APPLICATION_JSON)
            .header("X-Member-Id", from.toString())
            .headers { headers -> key?.let { headers.set("Idempotency-Key", it) } }
            .body(mapOf("toMemberId" to to, "amount" to amount))
            .exchange { _, response -> response.statusCode.value() to runCatching { response.bodyTo(Map::class.java) }.getOrNull() }

    private fun balance(memberId: Long): Long = wallet(memberId).first

    private fun count(table: String): Long = jdbc.sql("SELECT count(*) FROM $table").query(Long::class.java).single()

    private fun transferLedger(): List<Map<String, Any?>> =
        jdbc.sql(
            """
            SELECT w.member_id, l.entry_type, l.balance_delta, l.held_delta, l.ref_type, l.ref_id
            FROM wallet_ledger l JOIN wallet w ON w.id = l.wallet_id
            WHERE l.ref_type = 'TRANSFER' ORDER BY l.id
            """.trimIndent(),
        ).query().listOfRows()

    // ---- 완료 기준 1 (W-8)

    @Test
    fun `송금하면 보낸 지갑은 줄고 받은 지갑은 늘며 원장에 나간 줄과 들어온 줄이 한 쌍으로 남는다`() {
        charge(10_000, memberId = 1)
        charge(1_000, memberId = 2)

        val (status, body) = transfer(from = 1, to = 2, amount = 3_000)

        assertEquals(200, status)
        assertEquals(mapOf("transferId" to 1, "toMemberId" to 2, "amount" to 3_000), body)
        assertEquals(7_000L, balance(1))
        assertEquals(4_000L, balance(2))
        assertEquals(
            listOf(
                mapOf("member_id" to 1L, "entry_type" to "TRANSFER_OUT", "balance_delta" to -3_000L, "held_delta" to 0L, "ref_type" to "TRANSFER", "ref_id" to "1"),
                mapOf("member_id" to 2L, "entry_type" to "TRANSFER_IN", "balance_delta" to 3_000L, "held_delta" to 0L, "ref_type" to "TRANSFER", "ref_id" to "1"),
            ),
            transferLedger(),
        )
        assertInvariantsHold()
    }

    // ---- 완료 기준 2 (W-9)

    @Test
    fun `보낼 수 있는 금액이 모자라면 422 이고 아무것도 바뀌지 않는다`() {
        charge(1_000, memberId = 1)
        charge(1_000, memberId = 2)

        assertEquals(422, transfer(from = 1, to = 2, amount = 1_001).first)

        assertEquals(1_000L to 1_000L, balance(1) to balance(2))
        assertEquals(0, count("wallet_transfer"))
        assertEquals(emptyList(), transferLedger())
        // 모자라서 거절된 키는 남지 않는다. 잔액을 채운 뒤 같은 키로 다시 보낼 수 있다.
        charge(500, memberId = 1)
        assertEquals(200, transfer(from = 1, to = 2, amount = 1_001).first)
        assertInvariantsHold()
    }

    @Test
    fun `결제에 보류된 포인트는 보낼 수 없다`() {
        charge(1_000, memberId = 1)
        charge(1_000, memberId = 2)
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = false))
        pay(cardAmount = 1_000, pointAmount = 700)
        assertEquals(300L to 700L, wallet(1))

        assertEquals(422, transfer(from = 1, to = 2, amount = 301).first)
        assertEquals(200, transfer(from = 1, to = 2, amount = 300).first)

        assertEquals(0L to 700L, wallet(1))
    }

    // ---- 완료 기준 3 (W-10)

    @Test
    fun `금액이 0 이하이거나 자기 자신에게 보내거나 멱등 키가 없으면 400 이다`() {
        charge(1_000, memberId = 1)
        charge(1_000, memberId = 2)

        assertEquals(400, transfer(from = 1, to = 2, amount = 0).first)
        assertEquals(400, transfer(from = 1, to = 2, amount = -1).first)
        assertEquals(400, transfer(from = 1, to = 1, amount = 100).first)
        assertEquals(400, transfer(from = 1, to = 2, amount = 100, key = null).first)
        assertEquals(1_000L to 1_000L, balance(1) to balance(2))
    }

    @Test
    fun `보내는 회원이나 받는 회원의 지갑이 없으면 404 다`() {
        charge(1_000, memberId = 1)

        assertEquals(404, transfer(from = 1, to = 2, amount = 100).first)
        assertEquals(404, transfer(from = 3, to = 1, amount = 100).first)
        assertEquals(1_000L, balance(1))
        // 받는 쪽 지갑을 송금이 만들어 주지 않는다.
        assertEquals(1, count("wallet"))
    }

    // ---- 완료 기준 4 (W-11)

    @Test
    fun `같은 멱등 키로 같은 내용을 다시 보내면 한 번만 송금되고 처음 결과를 돌려준다`() {
        charge(1_000, memberId = 1)
        charge(1, memberId = 2)

        val first = transfer(from = 1, to = 2, amount = 300, key = "key-1")
        val second = transfer(from = 1, to = 2, amount = 300, key = "key-1")

        assertEquals(200 to 200, first.first to second.first)
        assertEquals(first.second, second.second)
        assertEquals(700L to 301L, balance(1) to balance(2))
        assertEquals(1, count("wallet_transfer"))
        assertInvariantsHold()
    }

    @Test
    fun `같은 멱등 키로 받는 회원이나 금액이 다르면 422 이고 송금되지 않는다`() {
        charge(1_000, memberId = 1)
        charge(1, memberId = 2)
        charge(1, memberId = 3)
        transfer(from = 1, to = 2, amount = 300, key = "key-1")

        assertEquals(422, transfer(from = 1, to = 2, amount = 400, key = "key-1").first)
        assertEquals(422, transfer(from = 1, to = 3, amount = 300, key = "key-1").first)

        assertEquals(Triple(700L, 301L, 1L), Triple(balance(1), balance(2), balance(3)))
        assertEquals(1, count("wallet_transfer"))
    }

    @Test
    fun `멱등 키는 보내는 회원별로 따로 본다`() {
        charge(1_000, memberId = 1)
        charge(1_000, memberId = 2)

        assertEquals(200, transfer(from = 1, to = 2, amount = 300, key = "key-1").first)
        assertEquals(200, transfer(from = 2, to = 1, amount = 100, key = "key-1").first)

        assertEquals(800L to 1_200L, balance(1) to balance(2))
    }

    @Test
    fun `같은 멱등 키의 송금이 동시에 와도 한 번만 송금된다`() {
        charge(1_000, memberId = 1)
        charge(1, memberId = 2)

        val statuses = runConcurrently(8) { transfer(from = 1, to = 2, amount = 300, key = "key-1").first }.map { it.getOrThrow() }

        assertEquals(List(8) { 200 }, statuses)
        assertEquals(700L to 301L, balance(1) to balance(2))
        assertEquals(1, count("wallet_transfer"))
        assertInvariantsHold()
    }

    // ---- 완료 기준 5 (X-14)

    @Test
    fun `서로에게 보내는 송금이 동시에 여러 건 와도 교착 없이 모두 끝나고 두 지갑의 합은 변하지 않는다`() {
        charge(10_000, memberId = 1)
        charge(10_000, memberId = 2)

        repeat(5) { round ->
            val statuses = runConcurrently(16) { index ->
                if (index % 2 == 0) transfer(from = 1, to = 2, amount = 100, key = "r$round-$index").first
                else transfer(from = 2, to = 1, amount = 100, key = "r$round-$index").first
            }.map { it.getOrThrow() }
            assertEquals(List(16) { 200 }, statuses)
        }

        assertEquals(10_000L to 10_000L, balance(1) to balance(2))
        assertEquals(80, count("wallet_transfer"))
        assertInvariantsHold()
    }

    @Test
    fun `세 지갑이 고리로 서로에게 보내는 송금이 동시에 여러 건 와도 교착 없이 모두 끝나고 세 지갑의 합은 변하지 않는다`() {
        (1L..3L).forEach { charge(10_000, memberId = it) }

        repeat(5) { round ->
            // 1→2, 2→3, 3→1 이 같은 순간에 겹친다.
            val statuses = runConcurrently(18) { index ->
                val from = index % 3 + 1L
                transfer(from = from, to = from % 3 + 1, amount = 100, key = "r$round-$index").first
            }.map { it.getOrThrow() }
            assertEquals(List(18) { 200 }, statuses)
        }

        assertEquals(listOf(10_000L, 10_000L, 10_000L), (1L..3L).map { balance(it) })
        assertEquals(90, count("wallet_transfer"))
        assertInvariantsHold()
    }

    // ---- 완료 기준 6 (X-15, X-16)

    @Test
    fun `한 지갑에서 잔액보다 많은 송금이 동시에 나가도 잔액으로 가능한 만큼만 성공한다`() {
        charge(1_000, memberId = 1)
        charge(1, memberId = 2)

        val statuses = runConcurrently(20) { transfer(from = 1, to = 2, amount = 100, key = "key-$it").first }.map { it.getOrThrow() }

        assertEquals(mapOf(200 to 10, 422 to 10), statuses.groupingBy { it }.eachCount())
        assertEquals(0L to 1_001L, balance(1) to balance(2))
        assertInvariantsHold()
    }

    @Test
    fun `같은 지갑에서 송금과 포인트 결제가 동시에 나가도 잔액으로 가능한 만큼만 성공한다`() {
        charge(1_000, memberId = 1)
        charge(1, memberId = 2)

        val statuses = runConcurrently(20) { index ->
            if (index % 2 == 0) "송금 ${transfer(from = 1, to = 2, amount = 100, key = "key-$index").first}"
            else "결제 ${pay(orderId = "order-$index", cardAmount = 0, pointAmount = 100).status.value()}"
        }.map { it.getOrThrow() }

        assertEquals(10, statuses.count { it.endsWith(" 200") }, statuses.toString())
        assertEquals(10, statuses.count { it.endsWith(" 422") }, statuses.toString())
        assertEquals(0L to 0L, wallet(1))
        assertInvariantsHold()
    }

    // ---- 완료 기준 7 (V10)

    @Test
    fun `송금의 원장 한 쌍이 어긋나면 V10 이 위반으로 돌려준다`() {
        charge(1_000, memberId = 1)
        charge(1, memberId = 2)
        transfer(from = 1, to = 2, amount = 300)
        assertTrue(checker.check(Invariants.V10).passed)

        jdbc.sql("UPDATE wallet_ledger SET balance_delta = balance_delta + 1 WHERE entry_type = 'TRANSFER_IN'").update()

        val result = checker.check(Invariants.V10)
        assertFalse(result.passed)
        assertEquals(listOf("transfer:1"), result.violations.map { it.subject })
    }

    @Test
    fun `송금 기록이 없는 송금 원장도 V10 이 위반으로 돌려준다`() {
        charge(1_000, memberId = 1)
        charge(1, memberId = 2)
        transfer(from = 1, to = 2, amount = 300)

        jdbc.sql("UPDATE wallet_ledger SET ref_id = '999' WHERE entry_type = 'TRANSFER_OUT'").update()

        assertEquals(2, checker.check(Invariants.V10).violations.size)
    }
}
