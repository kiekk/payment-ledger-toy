package com.kiekk.ledger.pgmock

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpStatus
import org.springframework.web.client.HttpServerErrorException
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** 완료 기준 3, 5: 각본 모드로 장애 E-1 ~ E-10 을 재현한다 */
class ScenarioFaultTest : PgMockTestSupport() {

    @Test
    fun `E-1 명확한 거절 - 한도 초과는 거절로 기록된다`() {
        val paymentId = newPaymentId()
        putScenario(paymentId, step("APPROVE", responseFault = "DECLINE_LIMIT"))

        val declined = approve(paymentId)

        assertEquals("DECLINED", declined["status"].asString())
        assertEquals("LIMIT_EXCEEDED", declined["declineReason"].asString())
        assertEquals(0, ledger()["approvedAmount"].asLong())
        assertEquals("DECLINED", receiver.awaitCount(1).single().eventType)
    }

    @Test
    fun `E-1 명확한 거절 - 잘못된 카드`() {
        val paymentId = newPaymentId()
        putScenario(paymentId, step("APPROVE", responseFault = "DECLINE_INVALID_CARD"))

        assertEquals("INVALID_CARD", approve(paymentId)["declineReason"].asString())
    }

    @Test
    fun `E-2 응답 지연 - 지정한 시간만큼 늦게 정상 응답한다`() {
        val paymentId = newPaymentId()
        putScenario(paymentId, step("APPROVE", responseDelayMs = 800))

        val startedAt = System.currentTimeMillis()
        val approved = approve(paymentId, using = patientClient)
        val elapsed = System.currentTimeMillis() - startedAt

        assertEquals("APPROVED", approved["status"].asString())
        assertTrue(elapsed >= 800, "elapsed=$elapsed")
    }

    @Test
    fun `E-3 처리하지 않고 타임아웃 - 호출한 쪽은 타임아웃을 보고 장부에는 아무것도 없다`() {
        val paymentId = newPaymentId()
        putScenario(paymentId, step("APPROVE", responseFault = "TIMEOUT", processBeforeFault = false))

        assertReadTimeout { approve(paymentId) }

        assertEquals(0, transactionCount())
        assertEquals(HttpStatus.NOT_FOUND, runCatching { findByMerchantPaymentId(paymentId) }.statusOfFailure())
    }

    @Test
    fun `E-4 처리한 뒤 타임아웃 - 호출한 쪽은 타임아웃을 보지만 장부에는 승인이 있다`() {
        val paymentId = newPaymentId()
        putScenario(paymentId, step("APPROVE", responseFault = "TIMEOUT", processBeforeFault = true))

        assertReadTimeout { approve(paymentId, amount = 3_000) }

        // 응답은 못 받았지만 조회하면 승인 상태다. 이것이 "결과 모름"을 조회로 확정해야 하는 이유다.
        val found = findByMerchantPaymentId(paymentId)
        assertEquals("APPROVED", found["transactions"][0]["status"].asString())
        assertEquals(3_000, ledger()["approvedAmount"].asLong())
    }

    @Test
    fun `E-4 처리한 뒤 타임아웃 - 같은 멱등 키로 다시 보내면 같은 거래를 돌려받고 이중 승인이 없다`() {
        val paymentId = newPaymentId()
        putScenario(paymentId, step("APPROVE", onCall = 1, responseFault = "TIMEOUT", processBeforeFault = true))

        assertReadTimeout { approve(paymentId, amount = 3_000) }
        val retried = approve(paymentId, amount = 3_000)

        assertEquals("APPROVED", retried["status"].asString())
        assertEquals(1, transactionCount())
        assertEquals(3_000, ledger()["approvedAmount"].asLong())
    }

    @Test
    fun `E-4 처리한 뒤 타임아웃 - 멱등 키 없이 다시 보내면 이중 승인이 된다`() {
        val paymentId = newPaymentId()
        putScenario(paymentId, step("APPROVE", onCall = 1, responseFault = "TIMEOUT", processBeforeFault = true))

        assertReadTimeout { approve(paymentId, amount = 3_000, idempotencyKey = null) }
        approve(paymentId, amount = 3_000, idempotencyKey = null)

        // 모의 서버는 막지 않는다. 막는 것은 결제 서버의 일이다.
        assertEquals(2, transactionCount())
        assertEquals(6_000, ledger()["approvedAmount"].asLong())
    }

    @Test
    fun `E-5 5xx - 처리하지 않고 500 을 낸 뒤 두 번째 호출은 성공한다`() {
        val paymentId = newPaymentId()
        putScenario(paymentId, step("APPROVE", onCall = 1, responseFault = "SERVER_ERROR"))

        val e = assertThrows<HttpServerErrorException> { approve(paymentId) }
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, e.statusCode)
        assertEquals(0, transactionCount())

        assertEquals("APPROVED", approve(paymentId)["status"].asString())
        assertEquals(1, transactionCount())
    }

    @Test
    fun `E-6 콜백 중복 - 같은 eventId 의 콜백이 3번 온다`() {
        val paymentId = newPaymentId()
        putScenario(paymentId, step("APPROVE", callbackCopies = 3))

        approve(paymentId)

        val callbacks = receiver.awaitCount(3)
        assertEquals(3, callbacks.size)
        assertEquals(1, callbacks.map { it.eventId }.toSet().size)
        // 전송 기록은 수신 측이 응답한 뒤에 남는다. 마지막 기록이 써질 때까지 잠깐 기다린다.
        val deadline = System.currentTimeMillis() + 2_000
        while (callbackLog().size < 3 && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(3, callbackLog().count { it == "SENT" })
    }

    @Test
    fun `E-7 콜백 순서 역전 - 취소 콜백이 승인 콜백보다 먼저 도착한다`() {
        val paymentId = newPaymentId()
        putScenario(paymentId, step("APPROVE", callbackDelayMs = 1_000), step("CANCEL"))

        val key = approve(paymentId)["transactionKey"].asString()
        cancel(key)

        val callbacks = receiver.awaitCount(2)
        assertEquals(listOf("CANCELED", "APPROVED"), callbacks.map { it.eventType })
        // 콜백의 순서와 무관하게 조회하면 현재 상태는 취소다.
        assertEquals("CANCELED", getTransaction(key)["status"].asString())
    }

    @Test
    fun `E-8 콜백 유실 - 보내지 않고 유실로 기록한다`() {
        val paymentId = newPaymentId()
        putScenario(paymentId, step("APPROVE", callbackDrop = true))

        approve(paymentId)

        Thread.sleep(500)
        assertEquals(0, receiver.received.size)
        assertEquals(listOf("DROPPED"), callbackLog())
    }

    @Test
    fun `E-9 콜백 지연 - 지정한 시간 뒤에 도착한다`() {
        val paymentId = newPaymentId()
        putScenario(paymentId, step("APPROVE", callbackDelayMs = 1_000))

        val startedAt = System.currentTimeMillis()
        approve(paymentId)

        Thread.sleep(400)
        assertEquals(0, receiver.received.size)
        val callback = receiver.awaitCount(1).single()
        assertTrue(callback.receivedAtMillis - startedAt >= 1_000, "delay=${callback.receivedAtMillis - startedAt}")
    }

    @Test
    fun `E-10 멱등 키 만료 - 유효 시간이 지난 키는 새 요청으로 처리된다`() {
        val paymentId = newPaymentId()
        putAdmin("idempotency-ttl", mapOf("ttlMs" to 200))

        val first = approve(paymentId, idempotencyKey = "key-1")
        Thread.sleep(400)
        val second = approve(paymentId, idempotencyKey = "key-1")

        assertNotEquals(first["transactionKey"].asString(), second["transactionKey"].asString())
        assertEquals(2, transactionCount())
    }

    @Test
    fun `각본은 지정한 호출에만 적용되고 다른 결제에는 영향이 없다`() {
        val scripted = newPaymentId()
        val other = newPaymentId()
        putScenario(scripted, step("APPROVE", onCall = 2, responseFault = "SERVER_ERROR"))

        assertEquals("APPROVED", approve(scripted, idempotencyKey = null)["status"].asString())
        assertThrows<HttpServerErrorException> { approve(scripted, idempotencyKey = null) }
        assertEquals("APPROVED", approve(scripted, idempotencyKey = null)["status"].asString())
        assertEquals("APPROVED", approve(other)["status"].asString())
    }

    @Test
    fun `취소에도 처리한 뒤 타임아웃을 낼 수 있다`() {
        val paymentId = newPaymentId()
        putScenario(paymentId, step("CANCEL", responseFault = "TIMEOUT", processBeforeFault = true))
        val key = approve(paymentId)["transactionKey"].asString()

        assertReadTimeout { cancel(key) }

        assertEquals("CANCELED", getTransaction(key)["status"].asString())
    }

    @Test
    fun `조회에도 장애를 낼 수 있다`() {
        val paymentId = newPaymentId()
        putScenario(paymentId, step("QUERY", onCall = 1, responseFault = "SERVER_ERROR"))
        approve(paymentId)

        assertThrows<HttpServerErrorException> { findByMerchantPaymentId(paymentId) }
        assertEquals(1, findByMerchantPaymentId(paymentId)["transactions"].size())
    }

    private fun callbackLog(): List<String> =
        jdbc.sql("SELECT delivery FROM pg_callback_log ORDER BY id").query(String::class.java).list().filterNotNull()

    private fun Result<*>.statusOfFailure(): Any? =
        (exceptionOrNull() as? org.springframework.web.client.HttpStatusCodeException)?.statusCode
}
