package com.kiekk.ledger.pgmock

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** M-12: 콜백 전송이 실패하면 설정한 횟수와 간격으로 같은 eventId 를 다시 보낸다 */
class CallbackRedeliveryTest : PgMockTestSupport() {

    @Test
    fun `수신 측이 5xx 로 답하면 성공할 때까지 같은 eventId 로 다시 보낸다`() {
        putAdmin("callback-retry", mapOf("maxRetries" to 5, "intervalMs" to 200))
        receiver.failuresLeft.set(2)

        approve(newPaymentId())
        awaitNoPending()

        val callbacks = receiver.received.toList()
        assertEquals(3, callbacks.size)
        assertEquals(1, callbacks.map { it.eventId }.toSet().size)
        assertEquals(listOf(1 to "FAILED", 2 to "FAILED", 3 to "SENT"), callbackLog())
        // 전송 사이에 설정한 간격을 둔다.
        val gaps = callbacks.zipWithNext { a, b -> b.receivedAtMillis - a.receivedAtMillis }
        assertTrue(gaps.all { it >= 200 }, "gaps=$gaps")
    }

    @Test
    fun `재전송을 모두 써도 실패하면 그만 보낸다`() {
        putAdmin("callback-retry", mapOf("maxRetries" to 2, "intervalMs" to 100))
        receiver.failuresLeft.set(Int.MAX_VALUE)

        approve(newPaymentId())
        awaitNoPending()

        // 첫 전송 1번과 재전송 2번
        assertEquals(listOf(1 to "FAILED", 2 to "FAILED", 3 to "FAILED"), callbackLog())
        Thread.sleep(300)
        assertEquals(3, receiver.received.size)
    }

    @Test
    fun `수신 측에 연결하지 못해도 다시 보낸다`() {
        putAdmin("callback-retry", mapOf("maxRetries" to 2, "intervalMs" to 100))
        val closedUrl = receiver.url
        receiver.close()

        approve(newPaymentId(), callbackUrl = closedUrl)
        awaitNoPending()

        assertEquals(listOf(1 to "FAILED", 2 to "FAILED", 3 to "FAILED"), callbackLog())
    }

    @Test
    fun `재전송 설정이 없으면 실패해도 한 번만 보낸다`() {
        receiver.failuresLeft.set(Int.MAX_VALUE)

        approve(newPaymentId())
        awaitNoPending()

        assertEquals(listOf(1 to "FAILED"), callbackLog())
        Thread.sleep(300)
        assertEquals(1, receiver.received.size)
    }

    @Test
    fun `중복 전송은 사본마다 따로 다시 보낸다`() {
        val paymentId = newPaymentId()
        putAdmin("callback-retry", mapOf("maxRetries" to 1, "intervalMs" to 100))
        putScenario(paymentId, step("APPROVE", callbackCopies = 2))
        receiver.failuresLeft.set(2)

        approve(paymentId)
        awaitNoPending()

        assertEquals(1, receiver.received.map { it.eventId }.toSet().size)
        assertEquals(
            listOf(Triple(1, 1, "FAILED"), Triple(1, 2, "SENT"), Triple(2, 1, "FAILED"), Triple(2, 2, "SENT")),
            jdbc.sql("SELECT copy_no, attempt_no, delivery FROM pg_callback_log ORDER BY copy_no, attempt_no")
                .query { rs, _ -> Triple(rs.getInt(1), rs.getInt(2), rs.getString(3)) }.list(),
        )
    }

    /** 재전송까지 모두 끝날 때까지 기다린다 */
    private fun awaitNoPending() {
        val deadline = System.currentTimeMillis() + 5_000
        while (pending() > 0) {
            check(System.currentTimeMillis() < deadline) { "콜백 전송이 5초 안에 끝나지 않았다" }
            Thread.sleep(20)
        }
    }

    private fun pending(): Int =
        patientClient.get().uri("/pg/admin/callbacks/pending").retrieve().body(Map::class.java)!!["pending"] as Int

    /** (시도 번호, 결과) */
    private fun callbackLog(): List<Pair<Int, String>> =
        jdbc.sql("SELECT attempt_no, delivery FROM pg_callback_log ORDER BY id")
            .query { rs, _ -> rs.getInt(1) to rs.getString(2) }.list()
}
