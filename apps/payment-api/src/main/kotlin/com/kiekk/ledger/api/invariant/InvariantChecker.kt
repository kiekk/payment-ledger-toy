package com.kiekk.ledger.api.invariant

import com.kiekk.ledger.api.pg.HttpPgClient
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component

@Component
class InvariantChecker(
    private val jdbcClient: JdbcClient,
    private val pgClient: HttpPgClient,
) {

    fun checkAll(): InvariantReport =
        InvariantReport((Invariants.all.map(::check) + checkPgLedger()).sortedBy { it.id })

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

    /**
     * V4: 내부에서 승인 상태인 결제의 카드 금액 합과 PG 가 실제로 승인한 금액 합을 비교한다.
     * 진행 중인 결제가 모두 끝난 시점에만 뜻이 있다. PG 장부를 읽지 못하면 통과가 아니라 위반으로 낸다.
     * 확인하지 못한 것을 "문제없음"으로 보고하지 않기 위해서다.
     */
    fun checkPgLedger(): InvariantResult {
        val vendor = pgClient.vendor
        val internal = jdbcClient.sql(
            "SELECT COALESCE(SUM(card_amount), 0) FROM payment WHERE status = 'APPROVED' AND pg_vendor = :vendor",
        ).param("vendor", vendor).query(Long::class.java).single()

        val violation = runCatching { pgClient.approvedAmountInLedger() }.fold(
            onSuccess = { pg ->
                if (pg == internal) null
                else InvariantViolation(V4_ID, "vendor:$vendor", "internal_approved=$internal pg_approved=$pg")
            },
            onFailure = { InvariantViolation(V4_ID, "vendor:$vendor", "PG 장부를 읽지 못했다: ${it.javaClass.simpleName}") },
        )
        return InvariantResult(V4_ID, V4_DESCRIPTION, listOfNotNull(violation))
    }

    companion object {
        const val V4_ID = "V4"
        const val V4_DESCRIPTION = "벤더별로 내부 승인 금액의 합은 PG 가 실제로 승인한 금액의 합과 같다"
    }
}
