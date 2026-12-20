package com.kiekk.ledger.api.invariant

/** docs/design/01-requirements.md 6장의 불변식. 단계가 진행되면 V6, V8, V9 를 추가한다. */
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

    val V3 = Invariant(
        id = "V3",
        description = "주문 하나에 진행 중이거나 승인된 결제는 최대 1건이다",
        violationSql = """
            SELECT 'order:' || p.order_id AS subject,
                   'live_payments=' || count(*) || ' ids=' || string_agg(p.id::text, ',' ORDER BY p.id) AS detail
            FROM payment p
            WHERE p.status IN ('REQUESTED', 'UNKNOWN', 'APPROVED', 'CANCEL_REQUESTED')
            GROUP BY p.order_id
            HAVING count(*) > 1
            ORDER BY p.order_id
        """.trimIndent(),
    )

    val V5 = Invariant(
        id = "V5",
        description = "같은 멱등 키로 만들어진 결제는 1건이다",
        violationSql = """
            SELECT 'member:' || p.member_id || ' key:' || p.idempotency_key AS subject,
                   'payments=' || count(*) AS detail
            FROM payment p
            GROUP BY p.member_id, p.idempotency_key
            HAVING count(*) > 1
            ORDER BY p.member_id, p.idempotency_key
        """.trimIndent(),
    )

    val V7 = Invariant(
        id = "V7",
        description = "결과가 정해지지 않은 결제가 10분 넘게 남아 있지 않다",
        violationSql = """
            SELECT 'payment:' || p.id AS subject,
                   'status=' || p.status || ' minutes=' ||
                   floor(EXTRACT(EPOCH FROM (now() - p.status_changed_at)) / 60)::bigint AS detail
            FROM payment p
            WHERE p.status IN ('REQUESTED', 'UNKNOWN', 'CANCEL_REQUESTED')
              AND p.status_changed_at < now() - interval '10 minutes'
            ORDER BY p.id
        """.trimIndent(),
    )

    /** DB 만 보고 검사할 수 있는 불변식. V4 는 PG 의 장부가 필요해서 InvariantChecker 가 따로 검사한다 */
    val all: List<Invariant> = listOf(V1, V2, V3, V5, V7)
}
