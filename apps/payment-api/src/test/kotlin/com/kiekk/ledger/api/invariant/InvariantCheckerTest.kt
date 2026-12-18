package com.kiekk.ledger.api.invariant

import com.kiekk.ledger.testing.DatabaseCleaner
import com.kiekk.ledger.testing.PostgresTestcontainersConfiguration
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 검사기 자체의 시험. 정상 데이터에서 0건을 내는 것만으로는
 * "문제없음"과 "검사가 돌지 않음"을 구분할 수 없으므로, 일부러 깨뜨린 데이터에서 위반을 찾는지 본다.
 */
@Import(PostgresTestcontainersConfiguration::class)
@SpringBootTest
class InvariantCheckerTest {

    @Autowired
    lateinit var checker: InvariantChecker

    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var transactionManager: PlatformTransactionManager

    @BeforeEach
    fun clean() {
        DatabaseCleaner.truncateAll(jdbc)
    }

    @Test
    fun `데이터가 없으면 모든 불변식이 통과한다`() {
        val report = checker.checkAll()

        assertTrue(report.passed)
        assertEquals(listOf("V1", "V2"), report.results.map { it.id })
    }

    @Test
    fun `잔액과 보류 금액이 원장의 합과 같으면 V1 위반이 없다`() {
        // 충전 1000, 결제 300 보류, 그중 확정. 잔액 700, 보류 0
        val settled = insertWallet(memberId = 1, balance = 700, held = 0)
        insertLedger(settled, "CHARGE", 1000, 0, "CHARGE_KEY", "k-1")
        insertLedger(settled, "HOLD", -300, 300, "PAYMENT", "p-1")
        insertLedger(settled, "CAPTURE", 0, -300, "PAYMENT", "p-1")
        // 충전 500, 결제 200 보류 중. 잔액 300, 보류 200
        val holding = insertWallet(memberId = 2, balance = 300, held = 200)
        insertLedger(holding, "CHARGE", 500, 0, "CHARGE_KEY", "k-2")
        insertLedger(holding, "HOLD", -200, 200, "PAYMENT", "p-2")
        // 원장이 없는 빈 지갑
        insertWallet(memberId = 3, balance = 0, held = 0)

        assertTrue(checker.check(Invariants.V1).passed)
    }

    @Test
    fun `원장 한 줄이 사라지면 V1 이 그 지갑만 위반으로 돌려준다`() {
        val broken = insertWallet(memberId = 1, balance = 1000, held = 0)
        insertLedger(broken, "CHARGE", 600, 0, "CHARGE_KEY", "k-1")
        insertLedger(broken, "CHARGE", 400, 0, "CHARGE_KEY", "k-2")
        val healthy = insertWallet(memberId = 2, balance = 500, held = 0)
        insertLedger(healthy, "CHARGE", 500, 0, "CHARGE_KEY", "k-3")
        assertTrue(checker.check(Invariants.V1).passed)

        jdbc.sql("DELETE FROM wallet_ledger WHERE ref_id = 'k-2'").update()

        val result = checker.check(Invariants.V1)
        assertFalse(result.passed)
        assertEquals(listOf("wallet:$broken"), result.violations.map { it.subject })
        assertEquals("balance=1000 ledger_balance=600 held=0 ledger_held=0", result.violations.single().detail)
    }

    @Test
    fun `잔액을 원장 없이 직접 바꾸면 V1 이 위반으로 돌려준다`() {
        val walletId = insertWallet(memberId = 1, balance = 1000, held = 0)
        insertLedger(walletId, "CHARGE", 1000, 0, "CHARGE_KEY", "k-1")

        jdbc.sql("UPDATE wallet SET balance = balance + 1 WHERE id = :id").param("id", walletId).update()

        val result = checker.check(Invariants.V1)
        assertEquals(listOf("wallet:$walletId"), result.violations.map { it.subject })
    }

    @Test
    fun `보류 금액이 원장과 다르면 V1 이 위반으로 돌려준다`() {
        // 보류 원장은 있는데 지갑의 보류 금액이 반영되지 않은 상태
        val walletId = insertWallet(memberId = 1, balance = 700, held = 0)
        insertLedger(walletId, "CHARGE", 1000, 0, "CHARGE_KEY", "k-1")
        insertLedger(walletId, "HOLD", -300, 300, "PAYMENT", "p-1")

        val result = checker.check(Invariants.V1)
        assertEquals(listOf("wallet:$walletId"), result.violations.map { it.subject })
    }

    @Test
    fun `원장만 있고 잔액이 0 인 지갑도 V1 이 위반으로 돌려준다`() {
        val walletId = insertWallet(memberId = 1, balance = 0, held = 0)
        insertLedger(walletId, "CHARGE", 1000, 0, "CHARGE_KEY", "k-1")

        val result = checker.check(Invariants.V1)
        assertEquals(listOf("wallet:$walletId"), result.violations.map { it.subject })
    }

    @Test
    fun `CHECK 제약이 없는 상태에서 음수 잔액이 생기면 V2 가 위반으로 돌려준다`() {
        // 평소에는 CHECK 제약이 막는다. 제약을 지운 트랜잭션 안에서 검사기를 돌리고 롤백한다.
        val violations = TransactionTemplate(transactionManager).execute { status ->
            jdbc.sql("ALTER TABLE wallet DROP CONSTRAINT ck_wallet_balance_non_negative").update()
            jdbc.sql("ALTER TABLE wallet DROP CONSTRAINT ck_wallet_held_non_negative").update()
            val negativeBalance = insertWallet(memberId = 1, balance = -1, held = 0)
            val negativeHeld = insertWallet(memberId = 2, balance = 0, held = -5)
            insertWallet(memberId = 3, balance = 0, held = 0)

            val result = checker.check(Invariants.V2)
            status.setRollbackOnly()
            result.violations.map { it.subject } to listOf("wallet:$negativeBalance", "wallet:$negativeHeld")
        }

        assertEquals(violations.second, violations.first)
        // 롤백으로 제약이 되살아났는지 확인한다.
        val constraints = jdbc.sql(
            "SELECT count(*) FROM pg_constraint WHERE conname IN " +
                "('ck_wallet_balance_non_negative', 'ck_wallet_held_non_negative')",
        ).query(Long::class.java).single()
        assertEquals(2, constraints)
    }

    private fun insertWallet(memberId: Long, balance: Long, held: Long): Long =
        jdbc.sql("INSERT INTO wallet (member_id, balance, held) VALUES (:memberId, :balance, :held) RETURNING id")
            .param("memberId", memberId)
            .param("balance", balance)
            .param("held", held)
            .query(Long::class.java)
            .single()

    private fun insertLedger(
        walletId: Long,
        entryType: String,
        balanceDelta: Long,
        heldDelta: Long,
        refType: String,
        refId: String,
    ) {
        jdbc.sql(
            """
            INSERT INTO wallet_ledger (wallet_id, entry_type, balance_delta, held_delta, ref_type, ref_id)
            VALUES (:walletId, :entryType, :balanceDelta, :heldDelta, :refType, :refId)
            """.trimIndent(),
        )
            .param("walletId", walletId)
            .param("entryType", entryType)
            .param("balanceDelta", balanceDelta)
            .param("heldDelta", heldDelta)
            .param("refType", refType)
            .param("refId", refId)
            .update()
    }
}
