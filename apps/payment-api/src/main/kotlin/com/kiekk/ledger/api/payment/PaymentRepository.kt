package com.kiekk.ledger.api.payment

import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.Timestamp
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneOffset

data class RecoveryTarget(val payment: Payment, val age: Duration)

/** 상태를 바꾸기 전의 상태와, 그 상태로 머문 시간 */
data class Transitioned(val from: PaymentStatus, val stayed: Duration)

@Repository
class PaymentRepository(
    private val jdbc: JdbcClient,
) {

    /**
     * 결제를 REQUESTED 로 만든다. 같은 회원의 같은 멱등 키가 이미 있으면 만들지 않고 null 을 돌려준다.
     * 같은 주문에 살아 있는 결제가 있으면 부분 유니크 인덱스 위반으로 DuplicateKeyException 이 난다.
     */
    fun insertIfAbsent(
        memberId: Long,
        idempotencyKey: String,
        orderId: String,
        pointAmount: Long,
        cardAmount: Long,
        pgVendor: String,
    ): Payment? =
        jdbc.sql(
            """
            INSERT INTO payment (member_id, idempotency_key, order_id, point_amount, card_amount, status, pg_vendor)
            VALUES (:memberId, :idempotencyKey, :orderId, :pointAmount, :cardAmount, 'REQUESTED', :pgVendor)
            ON CONFLICT (member_id, idempotency_key) DO NOTHING
            RETURNING *
            """.trimIndent(),
        )
            .param("memberId", memberId)
            .param("idempotencyKey", idempotencyKey)
            .param("orderId", orderId)
            .param("pointAmount", pointAmount)
            .param("cardAmount", cardAmount)
            .param("pgVendor", pgVendor)
            .query(MAPPER).optional().orElse(null)

    fun findById(id: Long): Payment? =
        jdbc.sql("SELECT * FROM payment WHERE id = :id").param("id", id).query(MAPPER).optional().orElse(null)

    /** 그 주문의 진행 중이거나 승인된 결제. 주문마다 많아야 1건이다 */
    fun findLiveByOrderId(orderId: String): Payment? =
        jdbc.sql("SELECT * FROM payment WHERE order_id = :orderId AND status IN ('REQUESTED', 'UNKNOWN', 'APPROVED', 'CANCEL_REQUESTED')")
            .param("orderId", orderId).query(MAPPER).optional().orElse(null)

    fun findByIdempotencyKey(memberId: Long, idempotencyKey: String): Payment? =
        jdbc.sql("SELECT * FROM payment WHERE member_id = :memberId AND idempotency_key = :key")
            .param("memberId", memberId).param("key", idempotencyKey).query(MAPPER).optional().orElse(null)

    /**
     * 상태가 [from] 가운데 하나일 때만 [to] 로 바꾼다. 바꿨으면 true 다.
     * 읽고 나서 바꾸는 것이 아니라 조건을 UPDATE 에 넣는다. 동시에 여러 곳에서 불러도 한 곳만 true 를 받는다.
     */
    fun transition(
        id: Long,
        from: Set<PaymentStatus>,
        to: PaymentStatus,
        pgTransactionKey: String? = null,
        failureReason: String? = null,
    ): Boolean = transitionFrom(id, from, to, pgTransactionKey, failureReason) != null

    /**
     * [transition] 과 같고, 바꿨으면 바꾸기 전의 상태와 그 상태로 머문 시간을 돌려준다. 바꾸지 못했으면 null 이다.
     * 바꾸기 전의 값을 같은 문장에서 잠그고 읽으므로, 읽은 뒤에 다른 곳이 먼저 바꾸는 틈이 없다.
     */
    fun transitionFrom(
        id: Long,
        from: Set<PaymentStatus>,
        to: PaymentStatus,
        pgTransactionKey: String? = null,
        failureReason: String? = null,
    ): Transitioned? =
        jdbc.sql(
            """
            WITH previous AS (
                SELECT id, status, status_changed_at FROM payment WHERE id = :id AND status IN (:from) FOR UPDATE
            )
            UPDATE payment p
            SET status = :to,
                pg_transaction_key = COALESCE(:pgTransactionKey::varchar, p.pg_transaction_key),
                failure_reason = COALESCE(:failureReason::varchar, p.failure_reason),
                status_changed_at = now()
            FROM previous
            WHERE p.id = previous.id
            RETURNING previous.status AS previous_status,
                      (EXTRACT(EPOCH FROM (now() - previous.status_changed_at)) * 1000)::bigint AS stayed_ms
            """.trimIndent(),
        )
            .param("to", to.name)
            .param("pgTransactionKey", pgTransactionKey)
            .param("failureReason", failureReason)
            .param("id", id)
            .param("from", from.map { it.name })
            .query { rs, _ -> Transitioned(PaymentStatus.valueOf(rs.getString("previous_status")), Duration.ofMillis(rs.getLong("stayed_ms"))) }
            .optional()
            .orElse(null)

    /** UNKNOWN 인 결제와, [requestedGrace] 넘게 REQUESTED 로 남은 결제 */
    fun findRecoveryTargets(requestedGrace: Duration, limit: Int): List<RecoveryTarget> =
        jdbc.sql(
            """
            SELECT *, (EXTRACT(EPOCH FROM (now() - requested_at)) * 1000)::bigint AS age_ms
            FROM payment
            WHERE status = 'UNKNOWN'
               OR (status = 'REQUESTED' AND requested_at < now() - (:graceMs * interval '1 millisecond'))
            ORDER BY id
            LIMIT :limit
            """.trimIndent(),
        )
            .param("graceMs", requestedGrace.toMillis())
            .param("limit", limit)
            .query { rs, rowNum -> RecoveryTarget(MAPPER.mapRow(rs, rowNum), Duration.ofMillis(rs.getLong("age_ms"))) }
            .list()

    /** 그 날짜(UTC)에 요청됐고 카드 승인이 살아 있는 결제. 대사가 "내부에만 있는 승인"을 찾을 때 쓴다 */
    fun findCardApprovedOn(pgVendor: String, date: LocalDate): List<Payment> =
        jdbc.sql(
            """
            SELECT * FROM payment
            WHERE pg_vendor = :pgVendor AND card_amount > 0
              AND status IN ('APPROVED', 'CANCEL_REQUESTED')
              AND requested_at >= :from AND requested_at < :until
            ORDER BY id
            """.trimIndent(),
        )
            .param("pgVendor", pgVendor)
            .param("from", Timestamp.from(date.atStartOfDay().toInstant(ZoneOffset.UTC)))
            .param("until", Timestamp.from(date.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC)))
            .query(MAPPER).list()

    fun insertAttempt(
        paymentId: Long,
        pgVendor: String,
        operation: AttemptOperation,
        caller: AttemptCaller,
        result: String,
        elapsedMs: Long,
    ) {
        jdbc.sql(
            """
            INSERT INTO payment_attempt (payment_id, pg_vendor, operation, caller, result, elapsed_ms)
            VALUES (:paymentId, :pgVendor, :operation, :caller, :result, :elapsedMs)
            """.trimIndent(),
        )
            .param("paymentId", paymentId)
            .param("pgVendor", pgVendor)
            .param("operation", operation.name)
            .param("caller", caller.name)
            .param("result", result)
            .param("elapsedMs", elapsedMs)
            .update()
    }

    companion object {
        val MAPPER = RowMapper { rs, _ ->
            Payment(
                id = rs.getLong("id"),
                memberId = rs.getLong("member_id"),
                idempotencyKey = rs.getString("idempotency_key"),
                orderId = rs.getString("order_id"),
                pointAmount = rs.getLong("point_amount"),
                cardAmount = rs.getLong("card_amount"),
                status = PaymentStatus.valueOf(rs.getString("status")),
                pgVendor = rs.getString("pg_vendor"),
                pgTransactionKey = rs.getString("pg_transaction_key"),
                failureReason = rs.getString("failure_reason"),
                requestedAt = rs.getTimestamp("requested_at").toInstant(),
                statusChangedAt = rs.getTimestamp("status_changed_at").toInstant(),
            )
        }
    }
}
