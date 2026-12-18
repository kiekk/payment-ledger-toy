package com.kiekk.ledger.pgmock

import com.kiekk.ledger.testing.runConcurrently
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpStatus
import org.springframework.web.client.HttpClientErrorException
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 완료 기준 1, 2: 기본 API 와 멱등 키 */
class PgPaymentApiTest : PgMockTestSupport() {

    @Test
    fun `health 가 UP 을 돌려준다`() {
        val body = client.get().uri("/actuator/health").retrieve().body(Map::class.java)!!

        assertEquals("UP", body["status"])
    }

    @Test
    fun `승인하면 장부에 승인 건이 남는다`() {
        val paymentId = newPaymentId()

        val approved = approve(paymentId, amount = 7_000, merchantOrderId = "order-1")

        assertEquals("APPROVED", approved["status"].asString())
        assertEquals("A", approved["vendor"].asString())
        assertTrue(approved["transactionKey"].asString().startsWith("A-"))
        val ledger = ledger()
        assertEquals(7_000, ledger["approvedAmount"].asLong())
        assertEquals(1, ledger["transactions"].size())
        assertEquals("order-1", ledger["transactions"][0]["merchantOrderId"].asString())
    }

    @Test
    fun `금액이 0 이하면 400 이고 장부에 남지 않는다`() {
        val e = assertThrows<HttpClientErrorException> { approve(newPaymentId(), amount = 0) }

        assertEquals(HttpStatus.BAD_REQUEST, e.statusCode)
        assertEquals(0, transactionCount())
    }

    @Test
    fun `거래 키로 조회한다`() {
        val approved = approve(newPaymentId())

        val found = getTransaction(approved["transactionKey"].asString())

        assertEquals(approved["transactionKey"].asString(), found["transactionKey"].asString())
        assertEquals("APPROVED", found["status"].asString())
    }

    @Test
    fun `가맹점 결제 ID 로 조회한다`() {
        val paymentId = newPaymentId()
        approve(paymentId)

        val found = findByMerchantPaymentId(paymentId)

        assertEquals(1, found["transactions"].size())
        assertEquals(paymentId, found["transactions"][0]["merchantPaymentId"].asString())
    }

    @Test
    fun `기록이 없는 거래를 조회하면 404 다`() {
        assertEquals(
            HttpStatus.NOT_FOUND,
            assertThrows<HttpClientErrorException> { getTransaction("A-none") }.statusCode,
        )
        assertEquals(
            HttpStatus.NOT_FOUND,
            assertThrows<HttpClientErrorException> { findByMerchantPaymentId("pay-none") }.statusCode,
        )
    }

    @Test
    fun `취소하면 장부의 승인 금액에서 빠진다`() {
        val approved = approve(newPaymentId(), amount = 5_000)

        val canceled = cancel(approved["transactionKey"].asString())

        assertEquals("CANCELED", canceled["status"].asString())
        assertNotNull(canceled["canceledAt"].asString())
        assertEquals(0, ledger()["approvedAmount"].asLong())
    }

    @Test
    fun `이미 취소된 거래를 다시 취소하면 409 ALREADY_CANCELED 다`() {
        val key = approve(newPaymentId())["transactionKey"].asString()
        cancel(key)

        val e = assertThrows<HttpClientErrorException> { cancel(key) }

        assertEquals(HttpStatus.CONFLICT, e.statusCode)
        assertTrue(e.responseBodyAsString.contains("ALREADY_CANCELED"))
    }

    @Test
    fun `거절된 거래는 취소할 수 없다`() {
        val paymentId = newPaymentId()
        putScenario(paymentId, step("APPROVE", responseFault = "DECLINE_LIMIT"))
        val key = approve(paymentId)["transactionKey"].asString()

        val e = assertThrows<HttpClientErrorException> { cancel(key) }

        assertEquals(HttpStatus.CONFLICT, e.statusCode)
        assertTrue(e.responseBodyAsString.contains("NOT_CANCELABLE"))
    }

    @Test
    fun `없는 거래를 취소하면 404 다`() {
        val e = assertThrows<HttpClientErrorException> { cancel("A-none") }

        assertEquals(HttpStatus.NOT_FOUND, e.statusCode)
    }

    @Test
    fun `같은 멱등 키의 승인 요청은 처음 결과를 돌려주고 장부는 1건이다`() {
        val paymentId = newPaymentId()

        val first = approve(paymentId, idempotencyKey = "key-1")
        val second = approve(paymentId, idempotencyKey = "key-1")

        assertEquals(first["transactionKey"].asString(), second["transactionKey"].asString())
        assertEquals(1, transactionCount())
    }

    @Test
    fun `같은 멱등 키로 동시에 10번 요청해도 장부는 1건이고 모두 같은 거래를 받는다`() {
        val paymentId = newPaymentId()

        val results = runConcurrently(10) { approve(paymentId, idempotencyKey = "key-1", using = patientClient) }

        assertTrue(results.all { it.isSuccess }, results.mapNotNull { it.exceptionOrNull() }.toString())
        assertEquals(1, results.map { it.getOrThrow()["transactionKey"].asString() }.toSet().size)
        assertEquals(1, transactionCount())
    }

    @Test
    fun `멱등 키가 다르면 같은 결제 ID 라도 거래가 따로 생긴다`() {
        val paymentId = newPaymentId()

        val first = approve(paymentId, idempotencyKey = "key-1")
        val second = approve(paymentId, idempotencyKey = "key-2")

        assertNotEquals(first["transactionKey"].asString(), second["transactionKey"].asString())
        assertEquals(2, transactionCount())
    }

    @Test
    fun `멱등 키 없이 보내면 매번 새 거래다`() {
        val paymentId = newPaymentId()

        approve(paymentId, idempotencyKey = null)
        approve(paymentId, idempotencyKey = null)

        assertEquals(2, transactionCount())
    }

    @Test
    fun `같은 멱등 키의 재요청은 콜백을 다시 보내지 않는다`() {
        val paymentId = newPaymentId()

        approve(paymentId, idempotencyKey = "key-1")
        approve(paymentId, idempotencyKey = "key-1")

        receiver.awaitCount(1)
        Thread.sleep(300)
        assertEquals(1, receiver.received.size)
    }
}
