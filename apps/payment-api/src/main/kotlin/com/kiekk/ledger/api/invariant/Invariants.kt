package com.kiekk.ledger.api.invariant

/** docs/design/01-requirements.md 6장의 불변식. 단계가 진행되면 V3 이후를 추가한다. */
object Invariants {

    val V1 = Invariant(
        id = "V1",
        description = "지갑의 잔액과 보류 금액은 원장의 합과 같다",
        violationSql = """
            SELECT 'wallet:' || w.id AS subject,
                   'balance=' || w.balance || ' ledger_balance=' || COALESCE(l.balance_sum, 0) ||
                   ' held=' || w.held || ' ledger_held=' || COALESCE(l.held_sum, 0) AS detail
            FROM wallet w
            LEFT JOIN (
                SELECT wallet_id,
                       SUM(balance_delta) AS balance_sum,
                       SUM(held_delta)    AS held_sum
                FROM wallet_ledger
                GROUP BY wallet_id
            ) l ON l.wallet_id = w.id
            WHERE w.balance <> COALESCE(l.balance_sum, 0)
               OR w.held <> COALESCE(l.held_sum, 0)
            ORDER BY w.id
        """.trimIndent(),
    )

    val V2 = Invariant(
        id = "V2",
        description = "잔액과 보류 금액은 음수가 아니다",
        violationSql = """
            SELECT 'wallet:' || w.id AS subject,
                   'balance=' || w.balance || ' held=' || w.held AS detail
            FROM wallet w
            WHERE w.balance < 0
               OR w.held < 0
            ORDER BY w.id
        """.trimIndent(),
    )

    val all: List<Invariant> = listOf(V1, V2)
}
