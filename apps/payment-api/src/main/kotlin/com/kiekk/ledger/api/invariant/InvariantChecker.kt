package com.kiekk.ledger.api.invariant

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component

@Component
class InvariantChecker(
    private val jdbcClient: JdbcClient,
) {

    fun checkAll(): InvariantReport = InvariantReport(Invariants.all.map(::check))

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
}
