package com.kiekk.ledger.api.reconciliation

import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.time.Instant
import java.time.LocalDate

enum class DiffKind { ONLY_IN_PG, ONLY_INTERNAL, STATUS_MISMATCH, AMOUNT_MISMATCH }

enum class DiffHandling { AUTO_FIXED, NEEDS_REVIEW, RESOLVED }

data class ReconciliationRun(
    val id: Long,
    val pgVendor: String,
    val targetDate: LocalDate,
    val startedAt: Instant,
    val finishedAt: Instant?,
    val comparedCount: Int,
    val diffCount: Int,
)

data class ReconciliationDiff(
    val kind: DiffKind,
    val paymentId: Long?,
    val pgTransactionKey: String?,
    val internalValue: String?,
    val pgValue: String?,
    val handling: DiffHandling,
    val note: String?,
) {
    /** 다시 돌려도 같은 차이가 두 번 남지 않게 하는 키 */
    val subject: String get() = paymentId?.let { "payment:$it" } ?: "tx:$pgTransactionKey"
}

@Repository
class ReconciliationRepository(
    private val jdbc: JdbcClient,
) {

    /** 그 벤더, 그 날짜의 실행 기록을 만든다. 이미 있으면 같은 행으로 다시 시작한다 */
    fun start(pgVendor: String, targetDate: LocalDate): Long =
        jdbc.sql(
            """
            INSERT INTO reconciliation_run (pg_vendor, target_date) VALUES (:pgVendor, :targetDate)
            ON CONFLICT (pg_vendor, target_date) DO UPDATE SET started_at = now(), finished_at = NULL
            RETURNING id
            """.trimIndent(),
        ).param("pgVendor", pgVendor).param("targetDate", targetDate).query(Long::class.java).single()

    fun insertDiffIfAbsent(runId: Long, diff: ReconciliationDiff) {
        jdbc.sql(
            """
            INSERT INTO reconciliation_diff
                (run_id, payment_id, pg_transaction_key, kind, subject, internal_value, pg_value, handling, note)
            VALUES (:runId, :paymentId, :pgTransactionKey, :kind, :subject, :internalValue, :pgValue, :handling, :note)
            ON CONFLICT (run_id, kind, subject) DO NOTHING
            """.trimIndent(),
        )
            .param("runId", runId)
            .param("paymentId", diff.paymentId)
            .param("pgTransactionKey", diff.pgTransactionKey)
            .param("kind", diff.kind.name)
            .param("subject", diff.subject)
            .param("internalValue", diff.internalValue)
            .param("pgValue", diff.pgValue)
            .param("handling", diff.handling.name)
            .param("note", diff.note)
            .update()
    }

    fun finish(runId: Long, comparedCount: Int) {
        jdbc.sql(
            """
            UPDATE reconciliation_run
            SET finished_at = now(), compared_count = :comparedCount,
                diff_count = (SELECT count(*) FROM reconciliation_diff WHERE run_id = :runId)
            WHERE id = :runId
            """.trimIndent(),
        ).param("comparedCount", comparedCount).param("runId", runId).update()
    }

    fun findRun(runId: Long): ReconciliationRun? =
        jdbc.sql("SELECT * FROM reconciliation_run WHERE id = :id").param("id", runId).query(RUN_MAPPER).optional().orElse(null)

    fun findDiffs(runId: Long): List<ReconciliationDiff> =
        jdbc.sql("SELECT * FROM reconciliation_diff WHERE run_id = :runId ORDER BY id").param("runId", runId).query(DIFF_MAPPER).list()

    companion object {
        private val RUN_MAPPER = RowMapper { rs, _ ->
            ReconciliationRun(
                id = rs.getLong("id"),
                pgVendor = rs.getString("pg_vendor"),
                targetDate = rs.getObject("target_date", LocalDate::class.java),
                startedAt = rs.getTimestamp("started_at").toInstant(),
                finishedAt = rs.getTimestamp("finished_at")?.toInstant(),
                comparedCount = rs.getInt("compared_count"),
                diffCount = rs.getInt("diff_count"),
            )
        }
        private val DIFF_MAPPER = RowMapper { rs, _ ->
            ReconciliationDiff(
                kind = DiffKind.valueOf(rs.getString("kind")),
                paymentId = rs.getObject("payment_id") as Long?,
                pgTransactionKey = rs.getString("pg_transaction_key"),
                internalValue = rs.getString("internal_value"),
                pgValue = rs.getString("pg_value"),
                handling = DiffHandling.valueOf(rs.getString("handling")),
                note = rs.getString("note"),
            )
        }
    }
}
