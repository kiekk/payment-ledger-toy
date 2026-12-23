package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.queue.ClaimableQueue
import com.kiekk.ledger.api.queue.Claimed
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.time.Duration
import java.util.UUID

data class ClaimedCallback(
    override val id: Long,
    val pgVendor: String,
    val pgEventId: String,
    val payload: String,
    override val claimToken: UUID,
    override val attempt: Int,
) : Claimed

@Repository
class CallbackInboxRepository(
    private val jdbc: JdbcClient,
) {
    /** 선점, 완료, 재시도 규칙 */
    val queue = ClaimableQueue(jdbc, table = "pg_callback_inbox", orderColumn = "received_at")

    /** 같은 벤더의 같은 이벤트가 이미 있으면 아무것도 하지 않는다. 새로 저장했으면 true 다 */
    fun insertIfAbsent(pgVendor: String, pgEventId: String, pgTransactionKey: String?, payload: String): Boolean =
        jdbc.sql(
            """
            INSERT INTO pg_callback_inbox (pg_vendor, pg_event_id, pg_transaction_key, payload)
            VALUES (:pgVendor, :pgEventId, :pgTransactionKey, :payload)
            ON CONFLICT (pg_vendor, pg_event_id) DO NOTHING
            """.trimIndent(),
        )
            .param("pgVendor", pgVendor)
            .param("pgEventId", pgEventId)
            .param("pgTransactionKey", pgTransactionKey)
            .param("payload", payload)
            .update() == 1

    /** [insertIfAbsent] 와 같되 새로 저장한 행의 ID 를 돌려준다. 이미 있으면 null 이다 */
    fun insertIfAbsentReturningId(pgVendor: String, pgEventId: String, pgTransactionKey: String?, payload: String): Long? =
        jdbc.sql(
            """
            INSERT INTO pg_callback_inbox (pg_vendor, pg_event_id, pg_transaction_key, payload)
            VALUES (:pgVendor, :pgEventId, :pgTransactionKey, :payload)
            ON CONFLICT (pg_vendor, pg_event_id) DO NOTHING
            RETURNING id
            """.trimIndent(),
        )
            .param("pgVendor", pgVendor)
            .param("pgEventId", pgEventId)
            .param("pgTransactionKey", pgTransactionKey)
            .param("payload", payload)
            .query(Long::class.java)
            .optional()
            .orElse(null)

    fun claim(claimedBy: String, lease: Duration, batchSize: Int): List<ClaimedCallback> =
        queue.claim(claimedBy, lease, batchSize, MAPPER)

    fun claimOne(id: Long, claimedBy: String, lease: Duration): ClaimedCallback? =
        queue.claimOne(id, claimedBy, lease, MAPPER)

    /** 다시 시도하기로 한 행이면 그때까지 남은 시간을, 아니면 null 을 돌려준다 */
    fun retryDelayOf(id: Long): Duration? =
        jdbc.sql(
            """
            SELECT GREATEST(0, ceil(extract(epoch FROM next_attempt_at - now()) * 1000))::bigint
            FROM pg_callback_inbox
            WHERE id = :id AND status = 'RETRY'
            """.trimIndent(),
        )
            .param("id", id)
            .query(Long::class.java)
            .optional()
            .map(Duration::ofMillis)
            .orElse(null)

    companion object {
        private val MAPPER = RowMapper { rs, _ ->
            ClaimedCallback(
                id = rs.getLong("id"),
                pgVendor = rs.getString("pg_vendor"),
                pgEventId = rs.getString("pg_event_id"),
                payload = rs.getString("payload"),
                claimToken = rs.getObject("claim_token", UUID::class.java),
                attempt = rs.getInt("attempt"),
            )
        }
    }
}
