package com.kiekk.ledger.api

import com.kiekk.ledger.testing.DatabaseCleaner
import com.kiekk.ledger.testing.PostgresTestcontainersConfiguration
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.simple.JdbcClient
import kotlin.test.assertEquals

/** 마이그레이션으로 만든 스키마가 구조로 막아야 하는 것을 실제로 막는지 확인한다. */
@Import(PostgresTestcontainersConfiguration::class)
@SpringBootTest
class WalletSchemaTest {

    @Autowired
    lateinit var jdbc: JdbcClient

    @BeforeEach
    fun clean() {
        DatabaseCleaner.truncateAll(jdbc)
    }

    @Test
    fun `마이그레이션이 wallet 과 wallet_ledger 테이블을 만든다`() {
        val tables = jdbc.sql(
            """
            SELECT table_name FROM information_schema.tables
            WHERE table_schema = 'public' AND table_name IN ('wallet', 'wallet_ledger')
            ORDER BY table_name
            """.trimIndent(),
        ).query(String::class.java).list()

        assertEquals(listOf("wallet", "wallet_ledger"), tables)
    }

    @Test
    fun `잔액은 음수가 될 수 없다`() {
        assertThrows<DataIntegrityViolationException> {
            jdbc.sql("INSERT INTO wallet (member_id, balance) VALUES (1, -1)").update()
        }
    }

    @Test
    fun `보류 금액은 음수가 될 수 없다`() {
        assertThrows<DataIntegrityViolationException> {
            jdbc.sql("INSERT INTO wallet (member_id, held) VALUES (1, -1)").update()
        }
    }

    @Test
    fun `회원 한 명은 지갑을 하나만 가진다`() {
        jdbc.sql("INSERT INTO wallet (member_id) VALUES (1)").update()

        assertThrows<DuplicateKeyException> {
            jdbc.sql("INSERT INTO wallet (member_id) VALUES (1)").update()
        }
    }

    @Test
    fun `같은 참조로 같은 종류의 원장을 두 번 기록할 수 없다`() {
        val walletId = insertWallet(memberId = 1)
        insertLedger(walletId, "HOLD", -100, 100, "PAYMENT", "p-1")

        assertThrows<DuplicateKeyException> {
            insertLedger(walletId, "HOLD", -100, 100, "PAYMENT", "p-1")
        }
    }

    @Test
    fun `같은 참조라도 종류가 다르면 기록할 수 있다`() {
        val walletId = insertWallet(memberId = 1)
        insertLedger(walletId, "HOLD", -100, 100, "PAYMENT", "p-1")
        insertLedger(walletId, "CAPTURE", 0, -100, "PAYMENT", "p-1")

        val count = jdbc.sql("SELECT count(*) FROM wallet_ledger").query(Long::class.java).single()
        assertEquals(2, count)
    }

    @Test
    fun `정해지지 않은 원장 종류는 기록할 수 없다`() {
        val walletId = insertWallet(memberId = 1)

        assertThrows<DataIntegrityViolationException> {
            insertLedger(walletId, "ADJUST", 100, 0, "PAYMENT", "p-1")
        }
    }

    @Test
    fun `없는 지갑의 원장은 기록할 수 없다`() {
        assertThrows<DataIntegrityViolationException> {
            insertLedger(walletId = 999, "CHARGE", 100, 0, "CHARGE_KEY", "k-1")
        }
    }

    private fun insertWallet(memberId: Long): Long =
        jdbc.sql("INSERT INTO wallet (member_id) VALUES (:memberId) RETURNING id")
            .param("memberId", memberId)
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
