package com.kiekk.ledger.api.sideeffect

import com.kiekk.ledger.api.queue.ClaimableQueue
import com.kiekk.ledger.api.queue.Claimed
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.time.Duration
import java.util.UUID

enum class SideEffectType { PG_CANCEL }

data class ClaimedSideEffect(
    override val id: Long,
    val type: SideEffectType,
    val paymentId: Long,
    override val claimToken: UUID,
    override val attempt: Int,
) : Claimed

@Repository
class SideEffectRepository(
    private val jdbc: JdbcClient,
) {
    val queue = ClaimableQueue(jdbc, table = "side_effect", orderColumn = "created_at")

    /**
     * 부수효과를 기록한다. 결제 상태를 바꾸는 트랜잭션 안에서 부른다.
     * 상태 변경이 커밋되면 이 행도 반드시 남고, 롤백되면 같이 사라진다. 한 결제에 같은 종류는 하나만 남는다.
     */
    fun insertIfAbsent(type: SideEffectType, paymentId: Long): Boolean =
        jdbc.sql(
            """
            INSERT INTO side_effect (effect_type, payment_id) VALUES (:type, :paymentId)
            ON CONFLICT (effect_type, payment_id) DO NOTHING
            """.trimIndent(),
        ).param("type", type.name).param("paymentId", paymentId).update() == 1

    fun claim(claimedBy: String, lease: Duration, batchSize: Int): List<ClaimedSideEffect> =
        queue.claim(claimedBy, lease, batchSize, MAPPER)

    companion object {
        private val MAPPER = RowMapper { rs, _ ->
            ClaimedSideEffect(
                id = rs.getLong("id"),
                type = SideEffectType.valueOf(rs.getString("effect_type")),
                paymentId = rs.getLong("payment_id"),
                claimToken = rs.getObject("claim_token", UUID::class.java),
                attempt = rs.getInt("attempt"),
            )
        }
    }
}
