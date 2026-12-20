package com.kiekk.ledger.api.payment

import com.kiekk.ledger.api.IntegrationTestSupport
import com.kiekk.ledger.api.invariant.InvariantChecker
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.web.client.RestClient
import kotlin.test.assertTrue

data class ApiResult(val status: HttpStatusCode, val body: Map<*, *>?) {
    val paymentId: Long get() = (body!!["paymentId"] as Number).toLong()
    val paymentStatus: String get() = body!!["status"] as String
}

/** 결제 API 를 실제 포트로 부르고, pg-mock 에 각본을 거는 테스트의 공통 부분 */
abstract class PaymentTestSupport : IntegrationTestSupport() {

    @Value("\${local.server.port}")
    var port: Int = 0

    @Autowired
    lateinit var repository: PaymentRepository

    @Autowired
    lateinit var recovery: PaymentRecovery

    @Autowired
    lateinit var checker: InvariantChecker

    private val api: RestClient by lazy { RestClient.create("http://localhost:$port") }
    val pg: RestClient by lazy { RestClient.create(pgMock.baseUrl) }

    fun pay(
        orderId: String = "order-1",
        cardAmount: Long = 7_000,
        idempotencyKey: String = "key-$orderId",
        memberId: Long = 1,
        pointAmount: Long? = null,
    ): ApiResult =
        api.post().uri("/api/v1/payments")
            .contentType(MediaType.APPLICATION_JSON)
            .header("X-Member-Id", memberId.toString())
            .header("Idempotency-Key", idempotencyKey)
            .body(
                buildMap<String, Any> {
                    put("orderId", orderId)
                    put("cardAmount", cardAmount)
                    pointAmount?.let { put("pointAmount", it) }
                },
            )
            .exchange { _, response -> ApiResult(response.statusCode, response.bodyTo(Map::class.java)) }

    fun getPayment(paymentId: Long, memberId: Long = 1): ApiResult =
        api.get().uri("/api/v1/payments/{id}", paymentId)
            .header("X-Member-Id", memberId.toString())
            .exchange { _, response -> ApiResult(response.statusCode, response.bodyTo(Map::class.java)) }

    /**
     * pg-mock 에 각본을 건다. 결제 서버는 결제 ID 를 PG 의 가맹점 결제 ID 로 보낸다.
     * 테스트마다 DB 를 비우고 번호를 다시 매기므로 첫 결제의 ID 는 1 이다.
     */
    fun pgScenario(paymentId: Long, vararg steps: Map<String, Any>) {
        pg.put().uri("/pg/admin/scenarios/{id}", paymentId.toString())
            .contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("steps" to steps.toList()))
            .retrieve().toBodilessEntity()
    }

    fun step(
        operation: String = "APPROVE",
        onCall: Int = 1,
        responseFault: String = "NONE",
        processBeforeFault: Boolean = false,
        responseDelayMs: Long = 0,
        callbackCopies: Int = 1,
        callbackDelayMs: Long = 0,
        callbackDrop: Boolean = false,
    ): Map<String, Any> = mapOf(
        "operation" to operation,
        "onCall" to onCall,
        "plan" to mapOf(
            "responseFault" to responseFault,
            "processBeforeFault" to processBeforeFault,
            "responseDelayMs" to responseDelayMs,
            "callback" to mapOf("copies" to callbackCopies, "delayMs" to callbackDelayMs, "drop" to callbackDrop),
        ),
    )

    fun pgLedger(): Map<*, *> = pg.get().uri("/pg/admin/ledger").retrieve().body(Map::class.java)!!

    fun pgTransactionCount(): Int = (pgLedger()["transactions"] as List<*>).size

    fun statusOf(paymentId: Long): PaymentStatus = repository.findById(paymentId)!!.status

    fun attempts(): List<Map<String, Any?>> =
        jdbc.sql("SELECT payment_id, operation, caller, result, elapsed_ms FROM payment_attempt ORDER BY id")
            .query().listOfRows()

    /** 결제가 요청된 시각을 과거로 옮긴다. 복구의 기한을 시험할 때 쓴다 */
    fun ageBy(paymentId: Long, seconds: Long) {
        jdbc.sql("UPDATE payment SET requested_at = now() - (:s * interval '1 second') WHERE id = :id")
            .param("s", seconds).param("id", paymentId).update()
    }

    fun assertInvariantsHold() {
        val report = checker.checkAll()
        assertTrue(report.passed, report.results.filterNot { it.passed }.toString())
    }
}
