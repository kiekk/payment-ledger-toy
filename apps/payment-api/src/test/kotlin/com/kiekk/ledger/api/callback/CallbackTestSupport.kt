package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.payment.PaymentTestSupport
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.web.client.RestClient
import java.util.UUID

abstract class CallbackTestSupport : PaymentTestSupport() {

    @Autowired
    lateinit var inbox: CallbackInboxRepository

    @Autowired
    lateinit var worker: CallbackWorker

    private val callbackApi: RestClient by lazy { RestClient.create("http://localhost:$port") }

    /** PG 가 보냈을 콜백과 같은 모양의 본문 */
    fun callbackBody(
        eventId: String = UUID.randomUUID().toString(),
        paymentId: Long = 1,
        eventType: String = "APPROVED",
    ): String =
        """{"eventId":"$eventId","eventType":"$eventType","vendor":"A","transactionKey":"A-forged",""" +
            """"merchantPaymentId":"$paymentId","merchantOrderId":"order-1","amount":7000,"occurredAt":"2026-12-20T00:00:00Z"}"""

    /** PG 를 거치지 않고 콜백 주소로 직접 보낸다 */
    fun postCallback(body: String, vendor: String = "A"): HttpStatusCode =
        callbackApi.post().uri("/api/v1/pg/{vendor}/callbacks", vendor)
            .contentType(MediaType.APPLICATION_JSON)
            .body(body)
            .exchange { _, response -> response.statusCode }

    fun inboxRows(): List<Map<String, Any?>> =
        jdbc.sql("SELECT * FROM pg_callback_inbox ORDER BY id").query().listOfRows()

    fun inboxStatuses(): List<String> = inboxRows().map { it["status"] as String }

    /** 다시 시도할 시각이나 리스 만료를 기다리지 않고 지금으로 당긴다 */
    fun makeDue() {
        jdbc.sql(
            """
            UPDATE pg_callback_inbox
            SET next_attempt_at = now() - interval '1 second'
            WHERE status = 'RETRY'
            """.trimIndent(),
        ).update()
    }

    fun expireLeases() {
        jdbc.sql("UPDATE pg_callback_inbox SET locked_until = now() - interval '1 second' WHERE status = 'PROCESSING'")
            .update()
    }

    /** 결제 서버를 거치지 않고 PG 의 거래를 취소한다. PG 는 취소 콜백을 보낸다 */
    fun cancelAtPg(transactionKey: String) {
        pg.post().uri("/pg/v1/payments/{key}/cancel", transactionKey).retrieve().toBodilessEntity()
    }

    fun await(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "${timeoutMs}ms 안에 조건이 채워지지 않았다" }
            Thread.sleep(20)
        }
    }
}
