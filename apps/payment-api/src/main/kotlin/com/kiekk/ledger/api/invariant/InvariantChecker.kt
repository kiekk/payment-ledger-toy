package com.kiekk.ledger.api.invariant

import com.kiekk.ledger.api.pg.PgClients
import com.kiekk.ledger.api.pg.PgLedgerApproval
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component

@Component
class InvariantChecker(
    private val jdbcClient: JdbcClient,
    private val pgClients: PgClients,
) {

    fun checkAll(): InvariantReport {
        val ledgers = readLedgers()
        return InvariantReport((Invariants.all.map(::check) + checkPgLedger(ledgers) + checkOrderApprovals(ledgers)).sortedBy { it.id.drop(1).toInt() })
    }

    fun check(invariant: Invariant): InvariantResult {
        val violations = jdbcClient.sql(invariant.violationSql)
            .query { rs, _ ->
                InvariantViolation(
                    invariantId = invariant.id,
                    subject = rs.getString("subject"),
                    detail = rs.getString("detail"),
                )
            }
            .list()
        return InvariantResult(invariant.id, invariant.description, violations)
    }

    /** 벤더별 장부의 살아 있는 승인. 읽지 못한 벤더는 실패로 남긴다 */
    private fun readLedgers(): Map<String, Result<List<PgLedgerApproval>>> =
        pgClients.all.associate { it.vendor to runCatching { it.approvedInLedger() } }

    /**
     * V4: 벤더마다 내부에서 승인 상태인 결제의 카드 금액 합과 PG 가 실제로 승인한 금액 합을 비교한다.
     * 진행 중인 결제가 모두 끝난 시점에만 뜻이 있다. PG 장부를 읽지 못하면 통과가 아니라 위반으로 낸다.
     * 확인하지 못한 것을 "문제없음"으로 보고하지 않기 위해서다.
     */
    fun checkPgLedger(ledgers: Map<String, Result<List<PgLedgerApproval>>> = readLedgers()): InvariantResult {
        val violations = ledgers.mapNotNull { (vendor, ledger) ->
            val internal = jdbcClient.sql(
                "SELECT COALESCE(SUM(card_amount), 0) FROM payment WHERE status = 'APPROVED' AND pg_vendor = :vendor",
            ).param("vendor", vendor).query(Long::class.java).single()

            ledger.fold(
                onSuccess = { approvals ->
                    val pg = approvals.sumOf { it.amount }
                    if (pg == internal) null
                    else InvariantViolation(V4_ID, "vendor:$vendor", "internal_approved=$internal pg_approved=$pg")
                },
                onFailure = { unreadable(V4_ID, vendor, it) },
            )
        }
        return InvariantResult(V4_ID, V4_DESCRIPTION, violations)
    }

    /**
     * V9: 주문 하나에 살아 있는 PG 승인은 모든 벤더를 통틀어 1건까지다.
     * 한 주문이 두 벤더에서 승인되면 회원의 카드에서 돈이 두 번 나간 것이다. 내부 DB 만 봐서는 보이지 않는다.
     */
    fun checkOrderApprovals(ledgers: Map<String, Result<List<PgLedgerApproval>>> = readLedgers()): InvariantResult {
        val unreadable = ledgers.mapNotNull { (vendor, ledger) -> ledger.exceptionOrNull()?.let { unreadable(V9_ID, vendor, it) } }
        val duplicated = ledgers.values.flatMap { it.getOrDefault(emptyList()) }
            .groupBy { it.merchantOrderId }
            .filterValues { it.size > 1 }
            .map { (orderId, approvals) ->
                InvariantViolation(V9_ID, "order:$orderId", approvals.joinToString(" ") { "${it.vendor}:${it.transactionKey}=${it.amount}" })
            }
            .sortedBy { it.subject }
        return InvariantResult(V9_ID, V9_DESCRIPTION, unreadable + duplicated)
    }

    private fun unreadable(invariantId: String, vendor: String, cause: Throwable) =
        InvariantViolation(invariantId, "vendor:$vendor", "PG 장부를 읽지 못했다: ${cause.javaClass.simpleName}")

    companion object {
        const val V4_ID = "V4"
        const val V4_DESCRIPTION = "벤더별로 내부 승인 금액의 합은 PG 가 실제로 승인한 금액의 합과 같다"
        const val V9_ID = "V9"
        const val V9_DESCRIPTION = "주문 하나에 취소되지 않은 PG 승인은 모든 벤더를 통틀어 최대 1건이다"
    }
}
