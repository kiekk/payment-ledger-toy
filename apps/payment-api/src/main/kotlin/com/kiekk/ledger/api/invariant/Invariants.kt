package com.kiekk.ledger.api.invariant

/** docs/design/01-requirements.md 6장의 불변식. 단계가 진행되면 V9 는 벤더가 둘이 되는 7단계에서 추가한다. */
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

    val V6 = Invariant(
        id = "V6",
        description = "취소된 결제의 환불 원장은 포인트를 썼으면 정확히 한 줄이고 금액이 포인트 금액과 같다",
        violationSql = """
            SELECT 'payment:' || p.id AS subject,
                   'point_amount=' || p.point_amount || ' refund_rows=' || count(l.id) ||
                   ' refunded=' || COALESCE(SUM(l.balance_delta), 0) AS detail
            FROM payment p
            LEFT JOIN wallet w ON w.member_id = p.member_id
            LEFT JOIN wallet_ledger l
                   ON l.wallet_id = w.id AND l.entry_type = 'REFUND'
                  AND l.ref_type = 'PAYMENT' AND l.ref_id = p.id::text
            WHERE p.status = 'CANCELED'
            GROUP BY p.id, p.point_amount
            HAVING COALESCE(SUM(l.balance_delta), 0) <> p.point_amount
                OR count(l.id) > 1
            ORDER BY p.id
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

    val V8 = Invariant(
        id = "V8",
        description = "보류 금액은 결과가 정해지지 않은 결제의 포인트 금액 합과 같다",
        violationSql = """
            SELECT 'wallet:' || w.id AS subject,
                   'held=' || w.held || ' unsettled_points=' || COALESCE(p.points, 0) AS detail
            FROM wallet w
            LEFT JOIN (
                SELECT member_id, SUM(point_amount) AS points
                FROM payment
                WHERE status IN ('REQUESTED', 'UNKNOWN')
                GROUP BY member_id
            ) p ON p.member_id = w.member_id
            WHERE w.held <> COALESCE(p.points, 0)
            ORDER BY w.id
        """.trimIndent(),
    )

    /** DB 만 보고 검사할 수 있는 불변식. V4 는 PG 의 장부가 필요해서 InvariantChecker 가 따로 검사한다 */
    val V10 = Invariant(
        id = "V10",
        description = "송금마다 보낸 지갑의 나간 줄과 받은 지갑의 들어온 줄이 같은 금액으로 하나씩 있다",
        violationSql = """
            SELECT 'transfer:' || t.id AS subject,
                   'amount=' || t.amount || ' out_lines=' || o.n || ' in_lines=' || i.n AS detail
            FROM wallet_transfer t
            CROSS JOIN LATERAL (
                SELECT count(*) AS n FROM wallet_ledger l
                WHERE l.wallet_id = t.from_wallet_id AND l.entry_type = 'TRANSFER_OUT' AND l.ref_type = 'TRANSFER'
                  AND l.ref_id = t.id::text AND l.balance_delta = -t.amount AND l.held_delta = 0
            ) o
            CROSS JOIN LATERAL (
                SELECT count(*) AS n FROM wallet_ledger l
                WHERE l.wallet_id = t.to_wallet_id AND l.entry_type = 'TRANSFER_IN' AND l.ref_type = 'TRANSFER'
                  AND l.ref_id = t.id::text AND l.balance_delta = t.amount AND l.held_delta = 0
            ) i
            WHERE o.n <> 1 OR i.n <> 1
            UNION ALL
            SELECT 'ledger:' || l.id AS subject, 'no transfer for ref_id=' || l.ref_id AS detail
            FROM wallet_ledger l
            WHERE l.ref_type = 'TRANSFER'
              AND NOT EXISTS (
                  SELECT 1 FROM wallet_transfer t
                  WHERE t.id::text = l.ref_id AND l.wallet_id IN (t.from_wallet_id, t.to_wallet_id)
              )
            ORDER BY subject
        """.trimIndent(),
    )

    val all: List<Invariant> = listOf(V1, V2, V3, V5, V6, V7, V8, V10)
}
