package com.kiekk.ledger.api.payment

import com.kiekk.ledger.api.IntegrationTestSupport
import com.kiekk.ledger.api.invariant.InvariantChecker
import com.kiekk.ledger.api.sideeffect.SideEffectWorker
import com.kiekk.ledger.api.wallet.Wallet
import com.kiekk.ledger.api.wallet.WalletService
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

    @Autowired
    lateinit var walletService: WalletService

    @Autowired
    lateinit var sideEffectWorker: SideEffectWorker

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

    fun cancel(paymentId: Long, memberId: Long = 1): ApiResult =
        api.post().uri("/api/v1/payments/{id}/cancel", paymentId)
            .header("X-Member-Id", memberId.toString())
            .exchange { _, response -> ApiResult(response.statusCode, response.bodyTo(Map::class.java)) }

    fun charge(amount: Long, memberId: Long = 1): Wallet = walletService.charge(memberId, amount, "charge-$memberId-$amount")

    /** (잔액, 보류 금액) */
    fun wallet(memberId: Long = 1): Pair<Long, Long> = walletService.findByMemberId(memberId)!!.let { it.balance to it.held }

    /** 결제에 딸린 원장 줄의 종류. 기록된 순서다 */
    fun ledgerOf(paymentId: Long): List<String> =
        jdbc.sql("SELECT entry_type FROM wallet_ledger WHERE ref_type = 'PAYMENT' AND ref_id = :id ORDER BY id")
            .param("id", paymentId.toString()).query(String::class.java).list().filterNotNull()

    fun sideEffects(): List<Map<String, Any?>> = jdbc.sql("SELECT * FROM side_effect ORDER BY id").query().listOfRows()

    /** 다시 시도할 시각을 기다리지 않고 지금으로 당긴다 */
    fun makeDue(table: String = "pg_callback_inbox") {
        jdbc.sql("UPDATE $table SET next_attempt_at = now() - interval '1 second' WHERE status = 'RETRY'").update()
    }

    fun expireLeases(table: String = "pg_callback_inbox") {
        jdbc.sql("UPDATE $table SET locked_until = now() - interval '1 second' WHERE status = 'PROCESSING'").update()
    }

    /** 결제 서버를 거치지 않고 PG 의 거래를 취소한다. PG 는 취소 콜백을 보낸다 */
    fun cancelAtPg(transactionKey: String) {
        pg.post().uri("/pg/v1/payments/{key}/cancel", transactionKey).retrieve().toBodilessEntity()
    }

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

    /** pg-mock 이 콜백 전송에 실패했을 때 몇 번, 어떤 간격으로 다시 보낼지 정한다 */
    fun pgCallbackRetry(maxRetries: Int, intervalMs: Long) {
        pg.put().uri("/pg/admin/callback-retry")
            .contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("maxRetries" to maxRetries, "intervalMs" to intervalMs))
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
