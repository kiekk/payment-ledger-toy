package com.kiekk.ledger.api.invariant

import com.kiekk.ledger.api.IntegrationTestSupport
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.client.RestClient
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** V3, V4, V5, V7 이 깨진 데이터에서 위반을 찾는다 */
@SpringBootTest
class PaymentInvariantTest : IntegrationTestSupport() {

    @Autowired
    lateinit var checker: InvariantChecker

    @Autowired
    lateinit var transactionManager: PlatformTransactionManager

    private fun insertPayment(orderId: String, key: String, status: String, cardAmount: Long = 7_000) {
        jdbc.sql(
            """
            INSERT INTO payment (member_id, idempotency_key, order_id, card_amount, status, pg_vendor)
            VALUES (1, :key, :orderId, :cardAmount, :status, 'A')
            """.trimIndent(),
        ).param("key", key).param("orderId", orderId).param("cardAmount", cardAmount).param("status", status).update()
    }

    private fun approveAtPg(merchantPaymentId: String, amount: Long) {
        RestClient.create(pgMock.baseUrl).post().uri("/pg/v1/payments")
            .contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("merchantPaymentId" to merchantPaymentId, "merchantOrderId" to "order-1", "amount" to amount))
            .retrieve().toBodilessEntity()
    }

    /** 제약을 없앤 상태에서만 만들 수 있는 데이터로 검사한다. 끝나면 롤백해서 제약을 되돌린다 */
    private fun withoutConstraint(ddl: String, block: () -> Unit) {
        TransactionTemplate(transactionManager).executeWithoutResult { status ->
            jdbc.sql(ddl).update()
            block()
            status.setRollbackOnly()
        }
    }

    @Test
    fun `주문 하나에 살아 있는 결제가 2건이면 V3 가 그 주문을 위반으로 돌려준다`() {
        withoutConstraint("DROP INDEX uk_payment_live_order") {
            insertPayment("order-1", "key-1", "APPROVED")
            insertPayment("order-1", "key-2", "UNKNOWN")
            insertPayment("order-2", "key-3", "APPROVED")
            insertPayment("order-2", "key-4", "FAILED")

            val result = checker.check(Invariants.V3)

            assertEquals(listOf("order:order-1"), result.violations.map { it.subject })
            assertEquals("live_payments=2 ids=1,2", result.violations.single().detail)
        }
    }

    @Test
    fun `같은 멱등 키의 결제가 2건이면 V5 가 위반으로 돌려준다`() {
        withoutConstraint("ALTER TABLE payment DROP CONSTRAINT uk_payment_idempotency_key") {
            insertPayment("order-1", "key-1", "FAILED")
            insertPayment("order-2", "key-1", "APPROVED")
            insertPayment("order-3", "key-2", "APPROVED")

            val result = checker.check(Invariants.V5)

            assertEquals(listOf("member:1 key:key-1"), result.violations.map { it.subject })
        }
    }

    @Test
    fun `결과가 정해지지 않은 채 10분 넘게 남은 결제를 V7 이 위반으로 돌려준다`() {
        insertPayment("order-1", "key-1", "UNKNOWN")
        insertPayment("order-2", "key-2", "REQUESTED")
        insertPayment("order-3", "key-3", "CANCEL_REQUESTED")
        insertPayment("order-4", "key-4", "UNKNOWN")
        insertPayment("order-5", "key-5", "APPROVED")
        jdbc.sql("UPDATE payment SET status_changed_at = now() - interval '11 minutes' WHERE id IN (1, 2, 3, 5)").update()
        jdbc.sql("UPDATE payment SET status_changed_at = now() - interval '9 minutes' WHERE id = 4").update()

        val result = checker.check(Invariants.V7)

        assertEquals(listOf("payment:1", "payment:2", "payment:3"), result.violations.map { it.subject })
        assertEquals("status=UNKNOWN minutes=11", result.violations.first().detail)
    }

    @Test
    fun `취소된 결제의 환불 원장이 없거나 금액이 다르거나 두 줄이면 V6 이 위반으로 돌려준다`() {
        jdbc.sql("INSERT INTO wallet (member_id, balance) VALUES (1, 0)").update()
        fun canceled(orderId: String, points: Long) = jdbc.sql(
            """
            INSERT INTO payment (member_id, idempotency_key, order_id, point_amount, card_amount, status, pg_vendor)
            VALUES (1, :orderId, :orderId, :points, 1000, 'CANCELED', 'A')
            """.trimIndent(),
        ).param("orderId", orderId).param("points", points).update()
        fun refund(paymentId: Long, amount: Long, type: String = "REFUND", refType: String = "PAYMENT") = jdbc.sql(
            """
            INSERT INTO wallet_ledger (wallet_id, entry_type, balance_delta, held_delta, ref_type, ref_id)
            VALUES (1, :type, :amount, 0, :refType, :id)
            """.trimIndent(),
        ).param("type", type).param("amount", amount).param("refType", refType).param("id", paymentId.toString()).update()

        canceled("ok", 3_000); refund(1, 3_000)
        canceled("no-refund", 3_000)
        canceled("wrong-amount", 3_000); refund(3, 2_000)
        canceled("no-points", 0)
        canceled("no-points-but-refunded", 0); refund(5, 500)

        val result = checker.check(Invariants.V6)

        assertEquals(listOf("payment:2", "payment:3", "payment:5"), result.violations.map { it.subject })
        assertEquals("point_amount=3000 refund_rows=0 refunded=0", result.violations.first().detail)
    }

    @Test
    fun `보류 금액이 결과가 정해지지 않은 결제의 포인트 합과 다르면 V8 이 위반으로 돌려준다`() {
        jdbc.sql("INSERT INTO wallet (member_id, balance, held) VALUES (1, 0, 3000), (2, 0, 3000), (3, 0, 0), (4, 0, 0)").update()
        fun payment(memberId: Long, status: String, points: Long) = jdbc.sql(
            """
            INSERT INTO payment (member_id, idempotency_key, order_id, point_amount, card_amount, status, pg_vendor)
            VALUES (:memberId, :key, :key, :points, 1000, :status, 'A')
            """.trimIndent(),
        ).param("memberId", memberId).param("key", "m$memberId-$status-$points").param("status", status).param("points", points).update()

        // 1번 회원: 보류 3000 = UNKNOWN 1000 + REQUESTED 2000. 승인된 결제는 세지 않는다.
        payment(1, "UNKNOWN", 1_000); payment(1, "REQUESTED", 2_000); payment(1, "APPROVED", 9_000)
        // 2번 회원: 보류 3000 인데 결제가 이미 승인됐다 (확정을 빠뜨림).
        payment(2, "APPROVED", 3_000)
        // 3번 회원: 결과가 정해지지 않은 결제가 있는데 보류가 0 이다.
        payment(3, "UNKNOWN", 500)

        val result = checker.check(Invariants.V8)

        assertEquals(listOf("wallet:2", "wallet:3"), result.violations.map { it.subject })
        assertEquals("held=3000 unsettled_points=0", result.violations.first().detail)
    }

    @Test
    fun `내부 승인 금액과 PG 승인 금액이 같으면 V4 위반이 없다`() {
        insertPayment("order-1", "key-1", "APPROVED", cardAmount = 7_000)
        insertPayment("order-2", "key-2", "FAILED", cardAmount = 9_000)
        approveAtPg("1", 7_000)

        assertTrue(checker.checkPgLedger().passed)
    }

    @Test
    fun `내부에서는 승인인데 PG 에 승인이 없으면 V4 가 위반으로 돌려준다`() {
        insertPayment("order-1", "key-1", "APPROVED", cardAmount = 7_000)

        val result = checker.checkPgLedger()

        assertEquals("internal_approved=7000 pg_approved=0", result.violations.single().detail)
    }

    @Test
    fun `PG 는 승인했는데 내부에서는 실패면 V4 가 위반으로 돌려준다`() {
        insertPayment("order-1", "key-1", "FAILED", cardAmount = 7_000)
        approveAtPg("1", 7_000)

        val result = checker.checkPgLedger()

        assertEquals("vendor:A", result.violations.single().subject)
        assertEquals("internal_approved=0 pg_approved=7000", result.violations.single().detail)
    }

    // ---- V9 (7단계)

    @Test
    fun `한 주문이 두 벤더에서 승인돼 있으면 V9 가 위반으로 돌려준다`() {
        approveAtPg("1", 7_000)
        assertTrue(checker.checkOrderApprovals().passed)

        // 같은 주문이 벤더 B 에서도 승인됐다. 회원의 카드에서 돈이 두 번 나갔다.
        RestClient.create(pgMockB.baseUrl).post().uri("/pg/v1/payments")
            .contentType(MediaType.APPLICATION_JSON)
            .header("Idempotency-Key", "2")
            .body(mapOf("merchantPaymentId" to "2", "merchantOrderId" to "order-1", "amount" to 7_000))
            .retrieve().toBodilessEntity()

        val violation = checker.checkOrderApprovals().violations.single()
        assertEquals("order:order-1", violation.subject)
        assertTrue(Regex("A:A-\\S+=7000 B:B-\\S+=7000").matches(violation.detail), violation.detail)
    }

    @Test
    fun `한쪽 승인이 취소되면 V9 위반이 아니다`() {
        approveAtPg("1", 7_000)
        val pgB = RestClient.create(pgMockB.baseUrl)
        val key = pgB.post().uri("/pg/v1/payments")
            .contentType(MediaType.APPLICATION_JSON)
            .header("Idempotency-Key", "2")
            .body(mapOf("merchantPaymentId" to "2", "merchantOrderId" to "order-1", "amount" to 7_000))
            .retrieve().body(Map::class.java)!!["transactionKey"]
        pgB.post().uri("/pg/v1/payments/{key}/cancel", key).retrieve().toBodilessEntity()

        assertTrue(checker.checkOrderApprovals().passed)
    }
}
