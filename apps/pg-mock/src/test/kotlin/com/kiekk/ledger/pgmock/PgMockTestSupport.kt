package com.kiekk.ledger.pgmock

import com.kiekk.ledger.pgmock.fault.MockState
import com.kiekk.ledger.testing.DatabaseCleaner
import com.kiekk.ledger.testing.PostgresTestcontainersConfiguration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.web.client.RestClient
import tools.jackson.databind.JsonNode
import java.net.SocketTimeoutException
import java.time.Duration
import java.util.UUID

/** 실제 포트로 띄운 pg-mock 에 HTTP 로 요청하는 테스트의 공통 부분 */
@Import(PostgresTestcontainersConfiguration::class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["pgmock.timeout-hold=1500ms"],
)
abstract class PgMockTestSupport {

    @Value("\${local.server.port}")
    var port: Int = 0

    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var state: MockState

    lateinit var receiver: CallbackReceiver

    /** 응답 타임아웃이 짧은 가맹점 클라이언트. TIMEOUT 장애에서 타임아웃을 본다 */
    val client: RestClient by lazy { clientWithReadTimeout(Duration.ofMillis(500)) }

    /** 관리용 호출과 느린 응답을 끝까지 기다리는 클라이언트 */
    val patientClient: RestClient by lazy { clientWithReadTimeout(Duration.ofSeconds(10)) }

    @BeforeEach
    fun setUpSupport() {
        DatabaseCleaner.truncateAll(jdbc)
        state.reset()
        receiver = CallbackReceiver()
    }

    @AfterEach
    fun tearDownSupport() {
        receiver.close()
    }

    fun newPaymentId(): String = "pay-${UUID.randomUUID()}"

    fun approve(
        merchantPaymentId: String,
        amount: Long = 10_000,
        idempotencyKey: String? = merchantPaymentId,
        merchantOrderId: String = "order-$merchantPaymentId",
        callbackUrl: String? = receiver.url,
        using: RestClient = client,
    ): JsonNode {
        val body = buildMap<String, Any> {
            put("merchantPaymentId", merchantPaymentId)
            put("merchantOrderId", merchantOrderId)
            put("amount", amount)
            callbackUrl?.let { put("callbackUrl", it) }
        }
        return using.post().uri("/pg/v1/payments")
            .contentType(MediaType.APPLICATION_JSON)
            .headers { headers -> idempotencyKey?.let { headers.set("Idempotency-Key", it) } }
            .body(body)
            .retrieve()
            .body(JsonNode::class.java)!!
    }

    fun cancel(transactionKey: String, using: RestClient = client): JsonNode =
        using.post().uri("/pg/v1/payments/{key}/cancel", transactionKey).retrieve().body(JsonNode::class.java)!!

    fun getTransaction(transactionKey: String): JsonNode =
        client.get().uri("/pg/v1/payments/{key}", transactionKey).retrieve().body(JsonNode::class.java)!!

    fun findByMerchantPaymentId(merchantPaymentId: String): JsonNode =
        client.get().uri("/pg/v1/payments?merchantPaymentId={id}", merchantPaymentId)
            .retrieve().body(JsonNode::class.java)!!

    fun ledger(): JsonNode = patientClient.get().uri("/pg/admin/ledger").retrieve().body(JsonNode::class.java)!!

    fun putScenario(merchantPaymentId: String, vararg steps: Map<String, Any>) {
        patientClient.put().uri("/pg/admin/scenarios/{id}", merchantPaymentId)
            .contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("steps" to steps.toList()))
            .retrieve().toBodilessEntity()
    }

    fun putAdmin(path: String, body: Any) {
        patientClient.put().uri("/pg/admin/$path")
            .contentType(MediaType.APPLICATION_JSON)
            .body(body)
            .retrieve().toBodilessEntity()
    }

    /** 각본의 한 단계 */
    fun step(
        operation: String,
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

    /** 호출한 쪽이 응답을 기다리다 읽기 타임아웃으로 끝났는지 확인한다 */
    fun assertReadTimeout(block: () -> Unit) {
        val thrown = runCatching(block).exceptionOrNull() ?: throw AssertionError("타임아웃이 나지 않았다")
        val causes = generateSequence(thrown) { it.cause }.toList()
        if (causes.none { it is SocketTimeoutException }) throw AssertionError("읽기 타임아웃이 아니다", thrown)
    }

    fun transactionCount(): Long = jdbc.sql("SELECT count(*) FROM pg_transaction").query(Long::class.java).single()

    private fun clientWithReadTimeout(readTimeout: Duration): RestClient {
        val factory = SimpleClientHttpRequestFactory()
        factory.setConnectTimeout(Duration.ofSeconds(2))
        factory.setReadTimeout(readTimeout)
        return RestClient.builder().baseUrl("http://localhost:$port").requestFactory(factory).build()
    }
}
