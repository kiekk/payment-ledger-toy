package com.kiekk.ledger.api.reconciliation

import com.kiekk.ledger.api.payment.PaymentStatus
import com.kiekk.ledger.api.payment.PaymentTestSupport
import com.kiekk.ledger.testing.runConcurrently
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.web.client.RestClient
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 6단계: 대사 (N-1 ~ N-6, X-10, E-11) */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ReconciliationTest : PaymentTestSupport() {

    @Autowired
    lateinit var jobLock: JobLock

    @Autowired
    lateinit var context: ApplicationContext

    private val today: LocalDate get() = LocalDate.now(ZoneOffset.UTC)
    private val internalApi: RestClient by lazy { RestClient.create("http://localhost:$port") }

    data class RunResult(val status: HttpStatusCode, val body: Map<*, *>?) {
        val run: Map<*, *> get() = body!!["run"] as Map<*, *>
        val runId: Long get() = (run["id"] as Number).toLong()

        @Suppress("UNCHECKED_CAST")
        val diffs: List<Map<String, Any?>> get() = body!!["diffs"] as List<Map<String, Any?>>
    }

    private fun reconcile(date: String = today.toString()): RunResult =
        internalApi.post().uri("/internal/reconciliations?vendor=A&date={date}", date)
            .exchange { _, response -> RunResult(response.statusCode, response.bodyTo(Map::class.java)) }

    private fun getRun(runId: Long): RunResult =
        internalApi.get().uri("/internal/reconciliations/{id}", runId)
            .exchange { _, response -> RunResult(response.statusCode, response.bodyTo(Map::class.java)) }

    /** 정산 파일에만 넣을 불일치 */
    private fun tamper(body: Map<String, Any>) {
        pg.put().uri("/pg/admin/settlement-tamper").contentType(MediaType.APPLICATION_JSON).body(body)
            .retrieve().toBodilessEntity()
    }

    private fun transactionKeyOf(paymentId: Long): String =
        (pgLedger()["transactions"] as List<*>).map { it as Map<*, *> }
            .single { it["merchantPaymentId"] == paymentId.toString() }["transactionKey"] as String

    private fun approveAtPg(merchantPaymentId: String, amount: Long) {
        pg.post().uri("/pg/v1/payments")
            .contentType(MediaType.APPLICATION_JSON)
            .header("Idempotency-Key", merchantPaymentId)
            .body(mapOf("merchantPaymentId" to merchantPaymentId, "merchantOrderId" to "order-x", "amount" to amount))
            .retrieve().toBodilessEntity()
    }

    private fun diffSummary(result: RunResult) = result.diffs.map { Triple(it["kind"], it["paymentId"], it["handling"]) }

    // ---- 완료 기준 1

    @Test
    fun `차이가 없으면 실행 기록만 남는다`() {
        charge(10_000)
        pay(orderId = "order-1", cardAmount = 7_000, pointAmount = 3_000)
        val refunded = pay(orderId = "order-2", cardAmount = 5_000).paymentId
        cancel(refunded)
        sideEffectWorker.processOnce()
        // 포인트만 쓴 결제는 PG 와 비교할 것이 없다.
        pay(orderId = "order-3", cardAmount = 0, pointAmount = 1_000)

        val result = reconcile()

        assertEquals(HttpStatus.OK, result.status)
        assertEquals("A" to today.toString(), result.run["pgVendor"] to result.run["targetDate"])
        assertEquals(2 to 0, result.run["comparedCount"] to result.run["diffCount"])
        assertNotNull(result.run["startedAt"])
        assertNotNull(result.run["finishedAt"])
        assertEquals(emptyList(), result.diffs)
    }

    @Test
    fun `실행 기록과 차이 목록을 실행 ID 로 조회한다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true, callbackDrop = true))
        pay()
        val runId = reconcile().runId

        val found = getRun(runId)

        assertEquals(HttpStatus.OK, found.status)
        assertEquals(1 to 1, found.run["comparedCount"] to found.run["diffCount"])
        assertEquals(1, found.diffs.size)
        assertEquals(HttpStatus.NOT_FOUND, getRun(999).status)
    }

    @Test
    fun `다른 날짜의 대사에는 오늘 결제가 들어가지 않는다`() {
        pay()

        val result = reconcile(today.minusDays(1).toString())

        assertEquals(0 to 0, result.run["comparedCount"] to result.run["diffCount"])
        assertEquals(HttpStatus.BAD_REQUEST, reconcile("not-a-date").status)
    }

    // ---- 완료 기준 3: 상태가 다름 → PG 조회 결과로 맞춘다

    @Test
    fun `내부는 UNKNOWN 인데 PG 가 승인했으면 APPROVED 로 맞추고 AUTO_FIXED 로 남긴다`() {
        charge(10_000)
        // 응답은 타임아웃, 콜백은 유실. 복구도 돌지 않았다.
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true, callbackDrop = true))
        val paymentId = pay(cardAmount = 7_000, pointAmount = 3_000).paymentId
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))

        val result = reconcile()

        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertEquals(7_000L to 0L, wallet())
        val diff = result.diffs.single()
        assertEquals("STATUS_MISMATCH" to "AUTO_FIXED", diff["kind"] to diff["handling"])
        assertEquals("UNKNOWN 7000" to "APPROVED 7000", diff["internalValue"] to diff["pgValue"])
        assertEquals(transactionKeyOf(paymentId), diff["pgTransactionKey"])
        // 정산 파일을 믿고 고친 것이 아니라 PG 를 조회했다.
        assertEquals(Triple("QUERY", "RECONCILIATION", "APPROVED"), attempts().last().let { Triple(it["operation"], it["caller"], it["result"]) })
        assertInvariantsHold()
    }

    @Test
    fun `내부는 APPROVED 인데 PG 에서 취소됐으면 CANCELED 로 맞추고 포인트를 환불한다`() {
        charge(10_000)
        val paymentId = pay(cardAmount = 7_000, pointAmount = 3_000).paymentId
        // PG 에서 취소됐고 그 콜백은 유실됐다.
        pgScenario(paymentId, step(operation = "CANCEL", callbackDrop = true))
        cancelAtPg(transactionKeyOf(paymentId))
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))

        val result = reconcile()

        assertEquals(PaymentStatus.CANCELED, statusOf(paymentId))
        assertEquals(10_000L to 0L, wallet())
        assertEquals(listOf(Triple("STATUS_MISMATCH", paymentId.toInt(), "AUTO_FIXED")), diffSummary(result))
        assertEquals("APPROVED 7000" to "CANCELED 7000", result.diffs.single().let { it["internalValue"] to it["pgValue"] })
        assertInvariantsHold()
    }

    @Test
    fun `실패로 확정한 결제에 PG 승인이 남아 있으면 결제는 두고 PG 취소를 기록한다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = false))
        val paymentId = pay(cardAmount = 7_000).paymentId
        ageBy(paymentId, seconds = 61)
        recovery.recoverOnce()
        assertEquals(PaymentStatus.FAILED, statusOf(paymentId))
        // PG 가 뒤늦게 승인했다. 콜백은 오지 않았다.
        approveAtPg(paymentId.toString(), 7_000)

        val result = reconcile()

        assertEquals(PaymentStatus.FAILED, statusOf(paymentId))
        assertEquals(listOf(Triple("STATUS_MISMATCH", paymentId.toInt(), "AUTO_FIXED")), diffSummary(result))
        assertEquals("PG_CANCEL" to "PENDING", sideEffects().single().let { it["effect_type"] to it["status"] })

        sideEffectWorker.processOnce()

        assertEquals(0, pgLedger()["approvedAmount"])
        assertInvariantsHold()
        // PG 취소까지 끝난 뒤에 다시 돌리면 새로 찾는 차이가 없다.
        assertEquals(1, reconcile().diffs.size)
    }

    // ---- 완료 기준 4: 사람이 볼 건

    @Test
    fun `금액이 다르면 고치지 않고 NEEDS_REVIEW 로 남긴다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true, callbackDrop = true))
        val paymentId = pay(cardAmount = 7_000).paymentId
        tamper(mapOf("amountOverrides" to mapOf(transactionKeyOf(paymentId) to 6_000)))

        val result = reconcile()

        val diff = result.diffs.single()
        assertEquals("AMOUNT_MISMATCH" to "NEEDS_REVIEW", diff["kind"] to diff["handling"])
        assertEquals("UNKNOWN 7000" to "APPROVED 6000", diff["internalValue"] to diff["pgValue"])
        // 금액이 다른 결제는 상태도 건드리지 않는다.
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))
        assertEquals(0, attempts().count { it["caller"] == "RECONCILIATION" })
    }

    @Test
    fun `PG 에만 있는 승인은 NEEDS_REVIEW 로 남긴다`() {
        pay()
        approveAtPg("999", 4_000)
        approveAtPg("not-a-number", 1_000)

        val result = reconcile()

        assertEquals(3, result.run["comparedCount"])
        assertEquals(
            setOf(Triple("ONLY_IN_PG", null, "NEEDS_REVIEW")),
            diffSummary(result).toSet(),
        )
        assertEquals(setOf("APPROVED 4000", "APPROVED 1000"), result.diffs.map { it["pgValue"] }.toSet())
        assertTrue(result.diffs.all { it["internalValue"] == null && it["pgTransactionKey"] != null })
    }

    @Test
    fun `내부에만 있는 승인은 NEEDS_REVIEW 로 남긴다`() {
        val kept = pay(orderId = "order-1", cardAmount = 7_000).paymentId
        val omitted = pay(orderId = "order-2", cardAmount = 5_000).paymentId
        tamper(mapOf("omittedTransactionKeys" to listOf(transactionKeyOf(omitted))))

        val result = reconcile()

        assertEquals(2, result.run["comparedCount"])
        assertEquals(listOf(Triple("ONLY_INTERNAL", omitted.toInt(), "NEEDS_REVIEW")), diffSummary(result))
        assertEquals("APPROVED 5000" to null, result.diffs.single().let { it["internalValue"] to it["pgValue"] })
        assertEquals(PaymentStatus.APPROVED, statusOf(omitted))
        assertEquals(PaymentStatus.APPROVED, statusOf(kept))
    }

    @Test
    fun `정산 파일에는 승인이라는데 PG 조회에는 기록이 없으면 고치지 않고 NEEDS_REVIEW 로 남긴다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = false))
        val paymentId = pay(cardAmount = 7_000).paymentId
        tamper(
            mapOf(
                "extraRows" to listOf(
                    mapOf(
                        "transactionKey" to "A-ghost", "merchantPaymentId" to paymentId.toString(), "merchantOrderId" to "order-1",
                        "amount" to 7_000, "type" to "APPROVED", "occurredAt" to "${today}T00:00:01Z",
                    ),
                ),
            ),
        )

        val result = reconcile()

        assertEquals(listOf(Triple("STATUS_MISMATCH", paymentId.toInt(), "NEEDS_REVIEW")), diffSummary(result))
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))
        assertEquals("NOT_FOUND", attempts().last()["result"])
    }

    // ---- 완료 기준 5 (N-5, X-10)

    @Test
    fun `잠금은 동시에 여럿이 얻으려 해도 하나만 얻는다`() {
        val tokens = runConcurrently(8) { jobLock.tryAcquire("job", Duration.ofMinutes(1)) }.map { it.getOrThrow() }

        assertEquals(1, tokens.count { it != null })
    }

    @Test
    fun `잠금은 풀거나 만료된 뒤에만 다시 얻을 수 있고, 남의 잠금은 풀지 못한다`() {
        val token = jobLock.tryAcquire("job", Duration.ofMinutes(1))!!
        assertNull(jobLock.tryAcquire("job", Duration.ofMinutes(1)))

        jobLock.release("job", "someone-else")
        assertNull(jobLock.tryAcquire("job", Duration.ofMinutes(1)))

        jobLock.release("job", token)
        val second = jobLock.tryAcquire("job", Duration.ofMinutes(1))
        assertNotNull(second)

        // 잠금을 쥔 서버가 죽었다. 만료 시각이 지나면 다른 서버가 가져간다.
        jdbc.sql("UPDATE job_lock SET locked_until = now() - interval '1 second' WHERE name = 'job'").update()
        assertNotNull(jobLock.tryAcquire("job", Duration.ofMinutes(1)))
        // 만료돼서 넘어간 잠금을 예전 주인이 풀지 못한다.
        jobLock.release("job", second)
        assertNull(jobLock.tryAcquire("job", Duration.ofMinutes(1)))
    }

    @Test
    fun `다른 쪽이 대사를 돌리는 중이면 409 로 건너뛰고 아무것도 하지 않는다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true, callbackDrop = true))
        val paymentId = pay().paymentId
        val token = jobLock.tryAcquire(ReconciliationService.lockName("A"), Duration.ofMinutes(1))!!

        assertEquals(HttpStatus.CONFLICT, reconcile().status)
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))
        assertEquals(0L, jdbc.sql("SELECT count(*) FROM reconciliation_run").query(Long::class.java).single())

        jobLock.release(ReconciliationService.lockName("A"), token)
        assertEquals(HttpStatus.OK, reconcile().status)
        // 대사가 끝나면 잠금을 푼다.
        assertEquals(HttpStatus.OK, reconcile().status)
    }

    @Test
    fun `대사를 동시에 여러 번 시작해도 실행 기록은 하나이고 자동 수정도 한 번이다`() {
        (1L..5L).forEach { id ->
            pgScenario(id, step(responseFault = "SERVER_ERROR", processBeforeFault = true, callbackDrop = true))
            pay(orderId = "order-$id", cardAmount = 1_000 * id)
        }

        val statuses = runConcurrently(4) { reconcile().status }.map { it.getOrThrow() }

        assertTrue(statuses.all { it == HttpStatus.OK || it == HttpStatus.CONFLICT }, statuses.toString())
        assertTrue(statuses.any { it == HttpStatus.OK })
        assertEquals(1L, jdbc.sql("SELECT count(*) FROM reconciliation_run").query(Long::class.java).single())
        assertEquals(5L, jdbc.sql("SELECT count(*) FROM reconciliation_diff").query(Long::class.java).single())
        assertTrue((1L..5L).all { statusOf(it) == PaymentStatus.APPROVED })
        assertInvariantsHold()
    }

    // ---- 완료 기준 6

    @Test
    fun `같은 날짜로 다시 돌려도 실행 기록과 차이 행이 늘지 않는다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true, callbackDrop = true))
        pay(orderId = "order-1", cardAmount = 7_000)
        pay(orderId = "order-2", cardAmount = 5_000)
        approveAtPg("999", 4_000)
        tamper(mapOf("omittedTransactionKeys" to listOf(transactionKeyOf(2))))

        val first = reconcile()
        val second = reconcile()

        assertEquals(first.runId, second.runId)
        assertEquals(
            setOf("STATUS_MISMATCH" to "AUTO_FIXED", "ONLY_IN_PG" to "NEEDS_REVIEW", "ONLY_INTERNAL" to "NEEDS_REVIEW"),
            first.diffs.map { it["kind"] to it["handling"] }.toSet(),
        )
        // 자동으로 맞춘 기록은 남아 있고, 두 번째 실행이 새로 더한 것은 없다.
        assertEquals(first.diffs, second.diffs)
        assertEquals(3 to 3, second.run["comparedCount"] to second.run["diffCount"])
        assertEquals(1L, jdbc.sql("SELECT count(*) FROM reconciliation_run").query(Long::class.java).single())
        assertEquals(1, attempts().count { it["caller"] == "RECONCILIATION" })
    }

    // ---- 완료 기준 7

    @Test
    fun `예약 작업은 설정으로 끌 수 있다`() {
        assertEquals(0, context.getBeanNamesForType(ReconciliationScheduler::class.java).size)
    }
}
