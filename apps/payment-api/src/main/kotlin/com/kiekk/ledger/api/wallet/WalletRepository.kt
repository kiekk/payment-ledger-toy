package com.kiekk.ledger.api.wallet

import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

@Repository
class WalletRepository(
    private val jdbc: JdbcClient,
) {

    fun findByMemberId(memberId: Long): Wallet? =
        jdbc.sql("SELECT * FROM wallet WHERE member_id = :memberId")
            .param("memberId", memberId).query(MAPPER).optional().orElse(null)

    fun findById(id: Long): Wallet? =
        jdbc.sql("SELECT * FROM wallet WHERE id = :id").param("id", id).query(MAPPER).optional().orElse(null)

    /** 지갑이 없으면 만든다. 동시에 불려도 유니크 제약 때문에 하나만 생긴다. */
    fun createIfAbsent(memberId: Long) {
        jdbc.sql("INSERT INTO wallet (member_id) VALUES (:memberId) ON CONFLICT (member_id) DO NOTHING")
            .param("memberId", memberId).update()
    }

    /**
     * 원장에 한 줄 추가한다. 같은 참조의 같은 종류가 이미 있으면 추가하지 않고 false 를 돌려준다.
     * 다른 트랜잭션이 같은 줄을 넣는 중이면 그 트랜잭션이 끝날 때까지 기다린다.
     */
    fun insertLedgerIfAbsent(
        walletId: Long,
        entryType: LedgerEntryType,
        balanceDelta: Long,
        heldDelta: Long,
        refType: LedgerRefType,
        refId: String,
    ): Boolean =
        jdbc.sql(
            """
            INSERT INTO wallet_ledger (wallet_id, entry_type, balance_delta, held_delta, ref_type, ref_id)
            VALUES (:walletId, :entryType, :balanceDelta, :heldDelta, :refType, :refId)
            ON CONFLICT (wallet_id, entry_type, ref_type, ref_id) DO NOTHING
            """.trimIndent(),
        )
            .param("walletId", walletId)
            .param("entryType", entryType.name)
            .param("balanceDelta", balanceDelta)
            .param("heldDelta", heldDelta)
            .param("refType", refType.name)
            .param("refId", refId)
            .update() == 1

    fun addBalance(walletId: Long, amount: Long) {
        jdbc.sql(
            """
            UPDATE wallet SET balance = balance + :amount, version = version + 1, updated_at = now()
            WHERE id = :id
            """.trimIndent(),
        ).param("amount", amount).param("id", walletId).update()
    }

    /** 잔액과 보류 금액을 함께 바꾼다. 어느 한쪽이라도 음수가 되면 바꾸지 않고 false 를 돌려준다 */
    fun applyDelta(walletId: Long, balanceDelta: Long, heldDelta: Long): Boolean =
        jdbc.sql(
            """
            UPDATE wallet
            SET balance = balance + :balanceDelta, held = held + :heldDelta, version = version + 1, updated_at = now()
            WHERE id = :id AND balance + :balanceDelta >= 0 AND held + :heldDelta >= 0
            """.trimIndent(),
        ).param("balanceDelta", balanceDelta).param("heldDelta", heldDelta).param("id", walletId).update() == 1

    companion object {
        val MAPPER = RowMapper { rs, _ ->
            Wallet(
                id = rs.getLong("id"),
                memberId = rs.getLong("member_id"),
                balance = rs.getLong("balance"),
                held = rs.getLong("held"),
                version = rs.getLong("version"),
            )
        }
    }
}
