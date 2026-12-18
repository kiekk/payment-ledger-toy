package com.kiekk.ledger.pgmock.payment

import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.time.Duration

@Repository
class PgTransactionRepository(
    private val jdbc: JdbcClient,
) {

    /** 유효 시간이 지난 멱등 키를 비운다. 그 키의 다음 요청은 새 요청으로 처리된다. */
    fun expireIdempotencyKey(idempotencyKey: String) {
        jdbc.sql(
            """
            UPDATE pg_transaction SET idempotency_key = NULL
            WHERE idempotency_key = :key AND idempotency_expires_at <= now()
            """.trimIndent(),
        ).param("key", idempotencyKey).update()
    }

    /**
     * 장부에 한 줄 추가한다. 같은 멱등 키의 행이 이미 있으면 추가하지 않고 null 을 돌려준다.
     * 동시에 같은 키로 들어와도 유니크 제약 때문에 한 행만 남는다.
     */
    fun insertIfAbsent(
        transactionKey: String,
        merchantPaymentId: String,
        merchantOrderId: String,
        amount: Long,
        status: PgTransactionStatus,
        declineReason: String?,
        idempotencyKey: String?,
        idempotencyTtl: Duration,
        callbackUrl: String?,
    ): PgTransaction? =
        jdbc.sql(
            """
            INSERT INTO pg_transaction (
                transaction_key, merchant_payment_id, merchant_order_id, amount, status, decline_reason,
                idempotency_key, idempotency_expires_at, callback_url, approved_at
            ) VALUES (
                :transactionKey, :merchantPaymentId, :merchantOrderId, :amount, :status, :declineReason,
                :idempotencyKey,
                CASE WHEN :idempotencyKey::varchar IS NULL THEN NULL
                     ELSE now() + (:ttlMs * interval '1 millisecond') END,
                :callbackUrl,
                CASE WHEN :status = 'APPROVED' THEN now() ELSE NULL END
            )
            ON CONFLICT (idempotency_key) DO NOTHING
            RETURNING *
            """.trimIndent(),
        )
            .param("transactionKey", transactionKey)
            .param("merchantPaymentId", merchantPaymentId)
            .param("merchantOrderId", merchantOrderId)
            .param("amount", amount)
            .param("status", status.name)
            .param("declineReason", declineReason)
            .param("idempotencyKey", idempotencyKey)
            .param("ttlMs", idempotencyTtl.toMillis())
            .param("callbackUrl", callbackUrl)
            .query(MAPPER)
            .optional()
            .orElse(null)

    /** 승인 상태일 때만 취소한다. 바뀐 행이 없으면 null 이다. */
    fun cancelIfApproved(transactionKey: String): PgTransaction? =
        jdbc.sql(
            """
            UPDATE pg_transaction SET status = 'CANCELED', canceled_at = now()
            WHERE transaction_key = :key AND status = 'APPROVED'
            RETURNING *
            """.trimIndent(),
        ).param("key", transactionKey).query(MAPPER).optional().orElse(null)

    fun findByIdempotencyKey(idempotencyKey: String): PgTransaction? =
        jdbc.sql("SELECT * FROM pg_transaction WHERE idempotency_key = :key")
            .param("key", idempotencyKey).query(MAPPER).optional().orElse(null)

    fun findByTransactionKey(transactionKey: String): PgTransaction? =
        jdbc.sql("SELECT * FROM pg_transaction WHERE transaction_key = :key")
            .param("key", transactionKey).query(MAPPER).optional().orElse(null)

    fun findByMerchantPaymentId(merchantPaymentId: String): List<PgTransaction> =
        jdbc.sql("SELECT * FROM pg_transaction WHERE merchant_payment_id = :id ORDER BY id")
            .param("id", merchantPaymentId).query(MAPPER).list()

    fun findAll(): List<PgTransaction> =
        jdbc.sql("SELECT * FROM pg_transaction ORDER BY id").query(MAPPER).list()

    companion object {
        val MAPPER = RowMapper { rs, _ ->
            PgTransaction(
                id = rs.getLong("id"),
                transactionKey = rs.getString("transaction_key"),
                merchantPaymentId = rs.getString("merchant_payment_id"),
                merchantOrderId = rs.getString("merchant_order_id"),
                amount = rs.getLong("amount"),
                status = PgTransactionStatus.valueOf(rs.getString("status")),
                declineReason = rs.getString("decline_reason"),
                callbackUrl = rs.getString("callback_url"),
                approvedAt = rs.getTimestamp("approved_at")?.toInstant(),
                canceledAt = rs.getTimestamp("canceled_at")?.toInstant(),
                createdAt = rs.getTimestamp("created_at").toInstant(),
            )
        }
    }
}
