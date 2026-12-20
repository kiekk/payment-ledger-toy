package com.kiekk.ledger.api.callback

import com.kiekk.ledger.testing.runConcurrently
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpStatus
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 완료 기준 1~3: 수신은 저장만 한다 (C-1 ~ C-3) */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CallbackReceiveTest : CallbackTestSupport() {

    @Test
    fun `콜백을 받으면 원문을 수신함에 저장하고 200 을 응답한다`() {
        val body = callbackBody(eventId = "event-1")

        assertEquals(HttpStatus.OK, postCallback(body))

        val row = inboxRows().single()
        assertEquals("A", row["pg_vendor"])
        assertEquals("event-1", row["pg_event_id"])
        assertEquals("A-forged", row["pg_transaction_key"])
        assertEquals(body, row["payload"])
        assertEquals("PENDING", row["status"])
        assertEquals(0, row["attempt"])
    }

    @Test
    fun `수신하면서 PG 를 호출하거나 결제를 바꾸지 않는다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true))
        val paymentId = pay().paymentId
        pgMock.awaitCallbacksDelivered()

        // PG 가 보낸 콜백이 이미 저장돼 있지만 처리는 워커의 일이다.
        assertEquals(listOf("PENDING"), inboxStatuses())
        assertEquals("UNKNOWN", statusOf(paymentId).name)
        assertEquals(listOf("APPROVE"), attempts().map { it["operation"] })
    }

    @Test
    fun `같은 콜백이 여러 번 와도 수신함에는 한 행이고 매번 200 이다`() {
        val body = callbackBody(eventId = "event-1")

        val statuses = (1..3).map { postCallback(body) }

        assertEquals(List(3) { HttpStatus.OK }, statuses)
        assertEquals(1, inboxRows().size)
    }

    @Test
    fun `같은 콜백이 동시에 10번 와도 수신함에는 한 행이고 모두 200 이다`() {
        val body = callbackBody(eventId = "event-1")

        val statuses = runConcurrently(10) { postCallback(body) }.map { it.getOrThrow() }

        assertEquals(List(10) { HttpStatus.OK }, statuses)
        assertEquals(1, inboxRows().size)
    }

    @Test
    fun `이벤트 ID 가 다르면 따로 저장한다`() {
        postCallback(callbackBody(eventId = "event-1"))
        postCallback(callbackBody(eventId = "event-2"))

        assertEquals(listOf("event-1", "event-2"), inboxRows().map { it["pg_event_id"] })
    }

    @Test
    fun `저장에 실패하면 5xx 를 응답해 PG 가 다시 보내게 한다`() {
        jdbc.sql("ALTER TABLE pg_callback_inbox RENAME TO pg_callback_inbox_broken").update()
        val status = try {
            postCallback(callbackBody(eventId = "event-1"))
        } finally {
            jdbc.sql("ALTER TABLE pg_callback_inbox_broken RENAME TO pg_callback_inbox").update()
        }

        assertTrue(status.is5xxServerError, "status=$status")
        assertEquals(0, inboxRows().size)

        // PG 가 다시 보내면 저장된다.
        assertEquals(HttpStatus.OK, postCallback(callbackBody(eventId = "event-1")))
        assertEquals(1, inboxRows().size)
    }

    @Test
    fun `모르는 벤더의 경로는 404 다`() {
        assertEquals(HttpStatus.NOT_FOUND, postCallback(callbackBody(), vendor = "B"))
        assertEquals(0, inboxRows().size)
    }

    @Test
    fun `이벤트 ID 가 없거나 JSON 이 아니면 400 이다`() {
        assertEquals(HttpStatus.BAD_REQUEST, postCallback("""{"eventType":"APPROVED"}"""))
        assertEquals(HttpStatus.BAD_REQUEST, postCallback("not json"))
        assertEquals(0, inboxRows().size)
    }
}
