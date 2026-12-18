package com.kiekk.ledger.pgmock.settlement

import com.kiekk.ledger.pgmock.fault.MockState
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

enum class SettlementType { APPROVED, CANCELED }

data class SettlementRow(
    val transactionKey: String,
    val merchantPaymentId: String,
    val merchantOrderId: String,
    val amount: Long,
    val type: SettlementType,
    val occurredAt: Instant,
)

/**
 * 정산 파일에만 넣는 불일치. 장부는 건드리지 않는다.
 * 대사가 "금액 다름", "내부에만 있음", "PG 에만 있음" 을 찾는지 시험하는 데 쓴다.
 */
data class SettlementTamper(
    /** 거래 키별로 정산 파일에 적을 금액 */
    val amountOverrides: Map<String, Long> = emptyMap(),
    /** 정산 파일에서 뺄 거래 키 */
    val omittedTransactionKeys: Set<String> = emptySet(),
    /** 정산 파일에만 있는 행 */
    val extraRows: List<SettlementRow> = emptyList(),
) {
    companion object {
        val NONE = SettlementTamper()
    }
}

@Service
class SettlementService(
    private val jdbc: JdbcClient,
    private val state: MockState,
) {

    /** [date] (UTC) 에 승인·취소된 건. 하루 안에 승인되고 취소된 거래는 두 줄로 나온다. */
    fun daily(date: LocalDate): List<SettlementRow> {
        val from = java.sql.Timestamp.from(date.atStartOfDay().toInstant(ZoneOffset.UTC))
        val until = java.sql.Timestamp.from(date.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC))
        val rows = jdbc.sql(
            """
            SELECT transaction_key, merchant_payment_id, merchant_order_id, amount,
                   'APPROVED' AS type, approved_at AS occurred_at
            FROM pg_transaction
            WHERE approved_at >= :from AND approved_at < :until
            UNION ALL
            SELECT transaction_key, merchant_payment_id, merchant_order_id, amount,
                   'CANCELED' AS type, canceled_at AS occurred_at
            FROM pg_transaction
            WHERE canceled_at >= :from AND canceled_at < :until
            ORDER BY occurred_at, transaction_key
            """.trimIndent(),
        )
            .param("from", from)
            .param("until", until)
            .query { rs, _ ->
                SettlementRow(
                    transactionKey = rs.getString("transaction_key"),
                    merchantPaymentId = rs.getString("merchant_payment_id"),
                    merchantOrderId = rs.getString("merchant_order_id"),
                    amount = rs.getLong("amount"),
                    type = SettlementType.valueOf(rs.getString("type")),
                    occurredAt = rs.getTimestamp("occurred_at").toInstant(),
                )
            }
            .list()

        val tamper = state.settlementTamper
        return rows
            .filterNot { it.transactionKey in tamper.omittedTransactionKeys }
            .map { row -> tamper.amountOverrides[row.transactionKey]?.let { row.copy(amount = it) } ?: row } +
            tamper.extraRows
    }
}
