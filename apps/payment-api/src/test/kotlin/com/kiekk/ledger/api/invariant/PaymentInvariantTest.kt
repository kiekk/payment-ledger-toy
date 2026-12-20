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
}
