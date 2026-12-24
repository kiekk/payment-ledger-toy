package com.kiekk.ledger.api.queue

import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.ResultSet
import java.time.Duration
import java.util.UUID

enum class QueueStatus { PENDING, PROCESSING, RETRY, DONE, FAILED, DEAD }

/** 선점한 행. [claimToken] 은 이번 선점에만 유효하다 */
interface Claimed {
    val id: Long
    val claimToken: UUID
    val attempt: Int
}

data class Claim(override val id: Long, override val claimToken: UUID, override val attempt: Int) : Claimed {
    companion object {
        fun of(rs: ResultSet) = Claim(rs.getLong("id"), rs.getObject("claim_token", UUID::class.java), rs.getInt("attempt"))
    }
}

/**
 * DB 테이블을 처리 대기열로 쓰는 규칙. 콜백 수신함과 부수효과가 같이 쓴다.
 * 테이블은 status, claim_token, claimed_by, claimed_at, locked_until, next_attempt_at, attempt,
 * last_error, processed_at 컬럼을 가져야 한다.
 */
class ClaimableQueue(
    private val jdbc: JdbcClient,
    private val table: String,
    /** 오래된 것부터 집기 위한 정렬 컬럼 */
    private val orderColumn: String,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * 처리할 행을 한 문장으로 선점한다. 후보는 대기 중인 행, 다시 시도할 때가 된 행, 리스가 지난 행이다.
     * SKIP LOCKED 라서 다른 워커가 고르는 중인 행은 건너뛴다. 기다리지 않고, 같은 행을 둘이 갖지도 않는다.
     * 이 문장이 끝나면 DB 잠금은 풀린다. 처리하는 동안의 배타는 잠금이 아니라 리스와 선점 토큰이 맡는다.
     */
    fun <T : Claimed> claim(claimedBy: String, lease: Duration, batchSize: Int, mapper: RowMapper<T>): List<T> =
        jdbc.sql(
            """
            UPDATE $table q
            SET status       = 'PROCESSING',
                claim_token  = :claimToken,
                claimed_by   = :claimedBy,
                claimed_at   = now(),
                locked_until = now() + (:leaseMs * interval '1 millisecond'),
                attempt      = q.attempt + 1
            WHERE q.id IN (
                SELECT id
                FROM $table
                WHERE (status IN ('PENDING', 'RETRY') AND (next_attempt_at IS NULL OR next_attempt_at <= now()))
                   OR (status = 'PROCESSING' AND locked_until < now())
                ORDER BY $orderColumn
                LIMIT :batchSize
                FOR UPDATE SKIP LOCKED
            )
            RETURNING q.*
            """.trimIndent(),
        )
            .param("claimToken", UUID.randomUUID())
            .param("claimedBy", claimedBy)
            .param("leaseMs", lease.toMillis())
            .param("batchSize", batchSize)
            .query(mapper)
            .list()
            .sortedBy { it.id }

    /**
     * 행 하나를 지정해서 선점한다. 이미 끝났거나 다른 워커의 리스가 살아 있으면 null 이다.
     * 다시 시도할 시각은 보지 않는다. 부르는 쪽이 그때까지 기다렸다가 부른다.
     */
    fun <T : Claimed> claimOne(id: Long, claimedBy: String, lease: Duration, mapper: RowMapper<T>): T? =
        jdbc.sql(
            """
            UPDATE $table
            SET status       = 'PROCESSING',
                claim_token  = :claimToken,
                claimed_by   = :claimedBy,
                claimed_at   = now(),
                locked_until = now() + (:leaseMs * interval '1 millisecond'),
                attempt      = attempt + 1
            WHERE id = :id
              AND (status IN ('PENDING', 'RETRY') OR (status = 'PROCESSING' AND locked_until < now()))
            RETURNING *
            """.trimIndent(),
        )
            .param("claimToken", UUID.randomUUID())
            .param("claimedBy", claimedBy)
            .param("leaseMs", lease.toMillis())
            .param("id", id)
            .query(mapper)
            .optional()
            .orElse(null)

    /**
     * 선점을 끝낸다. 아직 내 선점일 때(선점 토큰이 일치할 때)만 성공한다.
     * 리스가 지나 다른 워커가 다시 선점했으면 토큰이 바뀌어 있어서 false 다.
     */
    fun finish(
        claimed: Claimed,
        status: QueueStatus,
        lastError: String? = null,
        retryAfter: Duration? = null,
    ): Boolean =
        jdbc.sql(
            """
            UPDATE $table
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
            .param("id", claimed.id)
            .param("claimToken", claimed.claimToken)
            .update() == 1

    /**
     * 선점을 반납한다. 처리를 시도하지 않았으므로 시도 횟수도 되돌린다.
     * 결제를 맡은 벤더가 차단 중일 때 쓴다. 벤더 장애가 길어져도 재시도 한도를 쓰지 않는다.
     */
    fun release(claimed: Claimed, retryAfter: Duration): Boolean =
        jdbc.sql(
            """
            UPDATE $table
            SET status          = 'RETRY',
                attempt         = attempt - 1,
                next_attempt_at = now() + (:retryAfterMs * interval '1 millisecond'),
                locked_until    = NULL
            WHERE id = :id AND status = 'PROCESSING' AND claim_token = :claimToken
            """.trimIndent(),
        )
            .param("retryAfterMs", retryAfter.toMillis())
            .param("id", claimed.id)
            .param("claimToken", claimed.claimToken)
            .update() == 1

    /** 끝나지 않은(PENDING, RETRY, PROCESSING) 행 가운데 가장 오래된 것의 나이. 없으면 0 이다 */
    fun oldestUnfinishedAge(): Duration =
        jdbc.sql(
            """
            SELECT COALESCE(EXTRACT(EPOCH FROM (now() - min($orderColumn))) * 1000, 0)::bigint
            FROM $table
            WHERE status IN ('PENDING', 'RETRY', 'PROCESSING')
            """.trimIndent(),
        ).query(Long::class.java).single().let(Duration::ofMillis)

    /** 일시 실패: 간격을 두 배씩 늘려 가며 다시 시도하고, 한도를 넘으면 DEAD 로 둔다 */
    fun retryOrGiveUp(claimed: Claimed, cause: String, maxAttempts: Int, backoffBase: Duration) {
        if (claimed.attempt >= maxAttempts) {
            // 알림이 붙을 자리다. 지금은 로그만 남긴다.
            log.error("{} 처리를 포기한다 id={} attempt={} : {}", table, claimed.id, claimed.attempt, cause)
            finish(claimed, QueueStatus.DEAD, lastError = cause)
        } else {
            finish(claimed, QueueStatus.RETRY, lastError = cause, retryAfter = backoffBase.multipliedBy(1L shl (claimed.attempt - 1)))
        }
    }

    /** 영구 실패: 다시 해도 결과가 같다 */
    fun fail(claimed: Claimed, reason: String) {
        log.warn("{} 을 처리할 수 없다 id={} : {}", table, claimed.id, reason)
        finish(claimed, QueueStatus.FAILED, lastError = reason)
    }
}
