package com.kiekk.ledger.api.payment

import com.kiekk.ledger.testing.runConcurrently
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 완료 기준 1~3, 5, 6, 9: 결제 요청과 조회 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PaymentApiTest : PaymentTestSupport() {

    @Test
    fun `PG 가 승인하면 결제는 APPROVED 이고 PG 거래 키가 남는다`() {
        val result = pay(orderId = "order-1", cardAmount = 7_000)

        assertEquals(HttpStatus.OK, result.status)
        assertEquals("APPROVED", result.paymentStatus)
        val payment = repository.findById(result.paymentId)!!
        assertEquals(PaymentStatus.APPROVED, payment.status)
        assertEquals("A", payment.pgVendor)
        assertTrue(payment.pgTransactionKey!!.startsWith("A-"))
        assertEquals(7_000, pgLedger()["approvedAmount"])
        assertInvariantsHold()
    }

    @Test
    fun `결제를 조회한다`() {
        val paymentId = pay(cardAmount = 7_000).paymentId

        val found = getPayment(paymentId)

        assertEquals(HttpStatus.OK, found.status)
        assertEquals(
            mapOf(
                "paymentId" to 1, "orderId" to "order-1", "status" to "APPROVED",
                "cardAmount" to 7_000, "pointAmount" to 0, "failureReason" to null,
            ),
            found.body,
        )
    }

    @Test
    fun `남의 결제와 없는 결제는 404 다`() {
        val paymentId = pay(memberId = 1).paymentId

        assertEquals(HttpStatus.NOT_FOUND, getPayment(paymentId, memberId = 2).status)
        assertEquals(HttpStatus.NOT_FOUND, getPayment(999).status)
    }

    @Test
    fun `PG 가 명확히 거절하면 결제는 FAILED 이고 거절 사유가 남는다`() {
        pgScenario(1, step(responseFault = "DECLINE_LIMIT"))

        val result = pay()

        assertEquals(HttpStatus.OK, result.status)
        assertEquals("FAILED", result.paymentStatus)
        assertEquals("LIMIT_EXCEEDED", result.body!!["failureReason"])
        assertEquals(PaymentStatus.FAILED, statusOf(1))
        assertInvariantsHold()
    }

    @Test
    fun `PG 가 처리한 뒤 응답이 타임아웃이면 결제는 UNKNOWN 이고 응답은 202 PENDING 이다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true))

        val result = pay()

        assertEquals(HttpStatus.ACCEPTED, result.status)
        assertEquals("PENDING", result.paymentStatus)
        assertNull(result.body!!["failureReason"])
        assertEquals(PaymentStatus.UNKNOWN, statusOf(1))
        // PG 는 실제로 승인했다. 여기서 실패로 처리했다면 돈만 나간 결제가 된다.
        assertEquals(7_000, pgLedger()["approvedAmount"])
    }

    @Test
    fun `PG 가 처리하지 않고 타임아웃이어도 결제는 UNKNOWN 이다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = false))

        val result = pay()

        assertEquals(HttpStatus.ACCEPTED, result.status)
        assertEquals(PaymentStatus.UNKNOWN, statusOf(1))
        assertEquals(0, pgTransactionCount())
    }

    @Test
    fun `PG 가 5xx 를 내면 결제는 UNKNOWN 이다`() {
        pgScenario(1, step(responseFault = "SERVER_ERROR", processBeforeFault = true))

        val result = pay()

        assertEquals(HttpStatus.ACCEPTED, result.status)
        assertEquals(PaymentStatus.UNKNOWN, statusOf(1))
    }

    @Test
    fun `확인 중인 결제를 조회해도 202 PENDING 이다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true))
        val paymentId = pay().paymentId

        val found = getPayment(paymentId)

        assertEquals(HttpStatus.ACCEPTED, found.status)
        assertEquals("PENDING", found.paymentStatus)
    }

    @Test
    fun `같은 멱등 키로 다시 요청하면 같은 결제를 돌려주고 PG 를 다시 부르지 않는다`() {
        val first = pay(idempotencyKey = "key-1")
        val second = pay(idempotencyKey = "key-1")

        assertEquals(first.body, second.body)
        assertEquals(1, pgTransactionCount())
        assertEquals(1, attempts().size)
    }

    /** X-2 */
    @Test
    fun `같은 멱등 키로 동시에 2건을 보내면 결제는 1건이고 PG 승인 호출도 1번이다`() {
        // PG 를 느리게 해서 두 요청이 확실히 겹치게 한다.
        // 진 쪽 요청이 번호를 먼저 받아 가면 결제 ID 가 2 가 되므로 둘 다 걸어 둔다.
        pgScenario(1, step(responseDelayMs = 300))
        pgScenario(2, step(responseDelayMs = 300))

        val results = runConcurrently(2) { pay(idempotencyKey = "key-1") }.map { it.getOrThrow() }

        val paymentId = results.map { it.paymentId }.toSet().single()
        assertEquals(1L, jdbc.sql("SELECT count(*) FROM payment").query(Long::class.java).single())
        assertEquals(1, attempts().count { it["operation"] == "APPROVE" })
        assertEquals(1, pgTransactionCount())
        // 먼저 온 요청은 승인까지 보고, 겹친 요청은 진행 중인 결제를 그대로 돌려받는다.
        assertTrue(results.all { it.paymentStatus in setOf("APPROVED", "PENDING") }, results.toString())
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertInvariantsHold()
    }

    /** X-3 */
    @Test
    fun `같은 주문에 다른 멱등 키로 동시에 2건을 보내면 1건만 만들어지고 나머지는 409 다`() {
        pgScenario(1, step(responseDelayMs = 300))
        pgScenario(2, step(responseDelayMs = 300))

        val results = runConcurrently(2) { index -> pay(orderId = "order-1", idempotencyKey = "key-$index") }
            .map { it.getOrThrow() }

        assertEquals(
            listOf(HttpStatus.OK, HttpStatus.CONFLICT),
            results.map { it.status }.sortedBy { it.value() },
        )
        assertEquals(1L, jdbc.sql("SELECT count(*) FROM payment").query(Long::class.java).single())
        assertEquals(1, pgTransactionCount())
        assertInvariantsHold()
    }

    @Test
    fun `승인된 주문은 다른 멱등 키로 다시 결제할 수 없다`() {
        pay(orderId = "order-1", idempotencyKey = "key-1")

        assertEquals(HttpStatus.CONFLICT, pay(orderId = "order-1", idempotencyKey = "key-2").status)
    }

    @Test
    fun `확인 중인 주문도 다른 멱등 키로 다시 결제할 수 없다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true))
        pay(orderId = "order-1", idempotencyKey = "key-1")

        assertEquals(HttpStatus.CONFLICT, pay(orderId = "order-1", idempotencyKey = "key-2").status)
        assertEquals(1, pgTransactionCount())
    }

    @Test
    fun `실패한 주문은 새 멱등 키로 다시 결제할 수 있다`() {
        pgScenario(1, step(responseFault = "DECLINE_LIMIT"))
        val failed = pay(orderId = "order-1", idempotencyKey = "key-1")

        val retried = pay(orderId = "order-1", idempotencyKey = "key-2")

        assertEquals("FAILED", failed.paymentStatus)
        assertEquals("APPROVED", retried.paymentStatus)
        assertNotEquals(failed.paymentId, retried.paymentId)
        assertInvariantsHold()
    }

    /** P-2 */
    @Test
    fun `같은 멱등 키로 주문이나 금액이 다른 요청을 보내면 422 이고 아무것도 새로 생기지 않는다`() {
        charge(10_000)
        val first = pay(orderId = "order-1", cardAmount = 7_000, pointAmount = 500, idempotencyKey = "key-1")
        val walletBefore = wallet()

        val otherOrder = pay(orderId = "order-2", cardAmount = 7_000, pointAmount = 500, idempotencyKey = "key-1")
        val otherCard = pay(orderId = "order-1", cardAmount = 7_001, pointAmount = 500, idempotencyKey = "key-1")
        val otherPoint = pay(orderId = "order-1", cardAmount = 7_000, pointAmount = 501, idempotencyKey = "key-1")

        assertEquals(List(3) { HttpStatusCode.valueOf(422) }, listOf(otherOrder, otherCard, otherPoint).map { it.status })
        assertEquals(1L, jdbc.sql("SELECT count(*) FROM payment").query(Long::class.java).single())
        assertEquals(1, pgTransactionCount())
        assertEquals(1, attempts().size)
        assertEquals(walletBefore, wallet())
        // 같은 내용이면 여전히 처음 결제를 돌려준다.
        assertEquals(first.body, pay(orderId = "order-1", cardAmount = 7_000, pointAmount = 500, idempotencyKey = "key-1").body)
        assertInvariantsHold()
    }

    /** P-2 */
    @Test
    fun `같은 멱등 키로 금액이 다른 요청이 동시에 오면 결제는 1건이고 진 쪽은 422 다`() {
        pgScenario(1, step(responseDelayMs = 300))
        pgScenario(2, step(responseDelayMs = 300))

        val results = runConcurrently(2) { index -> pay(cardAmount = 7_000L + index, idempotencyKey = "key-1") }
            .map { it.getOrThrow() }

        assertEquals(setOf(200, 422), results.map { it.status.value() }.toSet())
        assertEquals(1L, jdbc.sql("SELECT count(*) FROM payment").query(Long::class.java).single())
        assertEquals(1, pgTransactionCount())
        assertInvariantsHold()
    }

    @Test
    fun `같은 멱등 키라도 회원이 다르면 다른 결제다`() {
        val first = pay(orderId = "order-1", idempotencyKey = "same-key", memberId = 1)
        val second = pay(orderId = "order-2", idempotencyKey = "same-key", memberId = 2)

        assertNotEquals(first.paymentId, second.paymentId)
    }

    @Test
    fun `금액이 음수이거나 합이 0 이면 400 이고 결제를 만들지 않는다`() {
        assertEquals(HttpStatus.BAD_REQUEST, pay(cardAmount = 0).status)
        assertEquals(HttpStatus.BAD_REQUEST, pay(cardAmount = -1).status)
        assertEquals(HttpStatus.BAD_REQUEST, pay(cardAmount = 7_000, pointAmount = -1).status)

        assertEquals(0L, jdbc.sql("SELECT count(*) FROM payment").query(Long::class.java).single())
        assertEquals(0, pgTransactionCount())
    }

    @Test
    fun `PG 호출마다 종류와 결과와 걸린 시간이 남는다`() {
        pgScenario(2, step(responseFault = "DECLINE_INVALID_CARD"))
        pgScenario(3, step(responseFault = "TIMEOUT", processBeforeFault = true))

        pay(orderId = "order-1")
        pay(orderId = "order-2")
        pay(orderId = "order-3")

        val attempts = attempts()
        assertEquals(
            listOf(
                Triple(1L, "APPROVE", "APPROVED"),
                Triple(2L, "APPROVE", "DECLINED"),
                Triple(3L, "APPROVE", "UNKNOWN"),
            ),
            attempts.map { Triple(it["payment_id"], it["operation"], it["result"]) },
        )
        assertTrue(attempts.all { it["caller"] == "REQUEST" })
        // 타임아웃으로 끝난 호출은 응답 타임아웃(500ms)만큼 걸렸다.
        assertNotNull(attempts[2]["elapsed_ms"])
        assertTrue((attempts[2]["elapsed_ms"] as Int) >= 450, attempts[2].toString())
    }
}
