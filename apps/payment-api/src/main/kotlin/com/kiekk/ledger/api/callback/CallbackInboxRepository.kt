package com.kiekk.ledger.api.callback

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.time.Duration
import java.util.UUID

enum class InboxStatus { PENDING, PROCESSING, RETRY, DONE, FAILED, DEAD }

/** 선점한 콜백. [claimToken] 은 이번 선점에만 유효하다 */
data class ClaimedCallback(
    val id: Long,
    val pgVendor: String,
    val pgEventId: String,
    val payload: String,
    val claimToken: UUID,
    val attempt: Int,
)

@Repository
class CallbackInboxRepository(
    private val jdbc: JdbcClient,
) {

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

    /**
     * 처리할 행을 한 문장으로 선점한다. 후보는 대기 중인 행, 다시 시도할 때가 된 행, 리스가 지난 행이다.
     * SKIP LOCKED 라서 다른 워커가 고르는 중인 행은 건너뛴다. 기다리지 않고, 같은 행을 둘이 갖지도 않는다.
     * 이 문장이 끝나면 DB 잠금은 풀린다. 처리하는 동안의 배타는 잠금이 아니라 리스와 선점 토큰이 맡는다.
     */
    fun claim(claimToken: UUID, claimedBy: String, lease: Duration, batchSize: Int): List<ClaimedCallback> =
        jdbc.sql(
            """
            UPDATE pg_callback_inbox i
            SET status       = 'PROCESSING',
                claim_token  = :claimToken,
                claimed_by   = :claimedBy,
                claimed_at   = now(),
                locked_until = now() + (:leaseMs * interval '1 millisecond'),
                attempt      = i.attempt + 1
            WHERE i.id IN (
                SELECT id
                FROM pg_callback_inbox
                WHERE (status IN ('PENDING', 'RETRY') AND (next_attempt_at IS NULL OR next_attempt_at <= now()))
                   OR (status = 'PROCESSING' AND locked_until < now())
                ORDER BY received_at
                LIMIT :batchSize
                FOR UPDATE SKIP LOCKED
            )
            RETURNING i.id, i.pg_vendor, i.pg_event_id, i.payload, i.claim_token, i.attempt
            """.trimIndent(),
        )
            .param("claimToken", claimToken)
            .param("claimedBy", claimedBy)
            .param("leaseMs", lease.toMillis())
            .param("batchSize", batchSize)
            .query { rs, _ ->
                ClaimedCallback(
                    id = rs.getLong("id"),
                    pgVendor = rs.getString("pg_vendor"),
                    pgEventId = rs.getString("pg_event_id"),
                    payload = rs.getString("payload"),
                    claimToken = rs.getObject("claim_token", UUID::class.java),
                    attempt = rs.getInt("attempt"),
                )
            }
            .list()
            .sortedBy { it.id }

    /**
     * 선점을 끝낸다. 아직 내 선점일 때(선점 토큰이 일치할 때)만 성공한다.
     * 리스가 지나 다른 워커가 다시 선점했으면 토큰이 바뀌어 있어서 false 다.
     */
    fun finish(
        callback: ClaimedCallback,
        status: InboxStatus,
        lastError: String? = null,
        retryAfter: Duration? = null,
    ): Boolean =
        jdbc.sql(
            """
            UPDATE pg_callback_inbox
            SET status          = :status,
                last_error      = :lastError,
                next_attempt_at = now() + (:retryAfterMs::bigint * interval '1 millisecond'),
                processed_at    = CASE WHEN :status = 'RETRY' THEN NULL ELSE now() END,
                locked_until    = NULL
            WHERE id = :id AND status = 'PROCESSING' AND claim_token = :claimToken
            """.trimIndent(),
        )
            .param("status", status.name)
            .param("lastError", lastError?.take(200))
            .param("retryAfterMs", retryAfter?.toMillis())
            .param("id", callback.id)
            .param("claimToken", callback.claimToken)
            .update() == 1
}
