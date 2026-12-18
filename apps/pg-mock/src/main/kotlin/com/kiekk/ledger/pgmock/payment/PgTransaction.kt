package com.kiekk.ledger.pgmock.payment

import java.time.Instant

enum class PgTransactionStatus { APPROVED, DECLINED, CANCELED }

data class PgTransaction(
    val id: Long,
    val transactionKey: String,
    val merchantPaymentId: String,
    val merchantOrderId: String,
    val amount: Long,
    val status: PgTransactionStatus,
    val declineReason: String?,
    val callbackUrl: String?,
    val approvedAt: Instant?,
    val canceledAt: Instant?,
    val createdAt: Instant,
)
