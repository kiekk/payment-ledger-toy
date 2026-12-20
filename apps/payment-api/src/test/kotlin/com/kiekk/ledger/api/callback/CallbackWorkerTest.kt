package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.payment.PaymentStatus
import com.kiekk.ledger.testing.runConcurrently
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import java.sql.Timestamp
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 완료 기준 4~7, 9~11: 선점, PG 조회 적용, 선점 토큰, 재시도 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CallbackWorkerTest : CallbackTestSupport() {

    /** "처리한 뒤 타임아웃"으로 UNKNOWN 인 결제와, PG 가 보낸 승인 콜백 1건이 수신함에 있는 상태 */
    private fun unknownPaymentWithCallback(vararg extraSteps: Map<String, Any>): Long {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true), *extraSteps)
        val paymentId = pay(cardAmount = 7_000).paymentId
        pgMock.awaitCallbacksDelivered()
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))
        assertEquals(listOf("PENDING"), inboxStatuses())
        return paymentId
    }

    // ---- 완료 기준 11

    @Test
    fun `처리한 뒤 타임아웃으로 UNKNOWN 이 된 결제를 복구 없이 콜백만으로 APPROVED 로 확정한다`() {
        val paymentId = unknownPaymentWithCallback()

        assertEquals(1, worker.processOnce())

        val payment = repository.findById(paymentId)!!
        assertEquals(PaymentStatus.APPROVED, payment.status)
        assertTrue(payment.pgTransactionKey!!.startsWith("A-"))
        assertEquals("APPROVED", getPayment(paymentId).paymentStatus)
        val row = inboxRows().single()
        assertEquals("DONE", row["status"])
        assertNotNull(row["processed_at"])
        assertInvariantsHold()
    }

    @Test
    fun `승인 요청에 이 서버의 콜백 주소를 실어 보낸다`() {
        pay()

        val callbackUrl = ((pgLedger()["transactions"] as List<*>).single() as Map<*, *>)["callbackUrl"]
        assertEquals("http://localhost:$port/api/v1/pg/A/callbacks", callbackUrl)
    }

    // ---- 완료 기준 5

    @Test
    fun `워커의 PG 조회가 payment_attempt 에 CALLBACK 으로 남는다`() {
        unknownPaymentWithCallback()

        worker.processOnce()

        assertEquals(
            listOf(Triple("APPROVE", "REQUEST", "UNKNOWN"), Triple("QUERY", "CALLBACK", "APPROVED")),
            attempts().map { Triple(it["operation"], it["caller"], it["result"]) },
        )
    }

    @Test
    fun `콜백 내용을 믿지 않는다 - 승인됐다는 위조 콜백이 와도 PG 에 기록이 없으면 결제는 그대로다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = false))
        val paymentId = pay().paymentId
        postCallback(callbackBody(paymentId = paymentId, eventType = "APPROVED"))

        assertEquals(0, worker.processOnce())

        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))
        val row = inboxRows().single()
        assertEquals("FAILED" to "PG_NO_RECORD", row["status"] to row["last_error"])
    }

    @Test
    fun `콜백 내용을 믿지 않는다 - 거절됐다는 위조 콜백이 와도 PG 가 승인했으면 APPROVED 다`() {
        val paymentId = unknownPaymentWithCallback()
        jdbc.sql("DELETE FROM pg_callback_inbox").update()
        postCallback(callbackBody(paymentId = paymentId, eventType = "DECLINED"))

        worker.processOnce()

        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertInvariantsHold()
    }

    @Test
    fun `모르는 결제의 콜백은 FAILED 로 기록하고 PG 를 부르지 않는다`() {
        postCallback(callbackBody(paymentId = 999))

        assertEquals(0, worker.processOnce())

        val row = inboxRows().single()
        assertEquals("FAILED" to "PAYMENT_NOT_FOUND", row["status"] to row["last_error"])
        assertEquals(0, attempts().size)
    }

    @Test
    fun `이미 확정된 결제의 콜백은 상태를 바꾸지 않고 DONE 이 된다`() {
        val paymentId = pay().paymentId
        pgMock.awaitCallbacksDelivered()
        val changedAt = repository.findById(paymentId)!!.statusChangedAt

        assertEquals(1, worker.processOnce())

        val payment = repository.findById(paymentId)!!
        assertEquals(PaymentStatus.APPROVED to changedAt, payment.status to payment.statusChangedAt)
        assertEquals(listOf("DONE"), inboxStatuses())
    }

    @Test
    fun `PG 가 같은 콜백을 3번 보내도 수신함은 한 행이고 처리도 한 번이다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true, callbackCopies = 3))
        val paymentId = pay().paymentId
        pgMock.awaitCallbacksDelivered()

        assertEquals(1, inboxRows().size)
        assertEquals(1, worker.processOnce())
        assertEquals(0, worker.processOnce())
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertEquals(1, attempts().count { it["caller"] == "CALLBACK" })
    }

    // ---- 완료 기준 4 (C-4, X-5)

    @Test
    fun `선점하면 선점 토큰과 리스 만료 시각이 적힌다`() {
        postCallback(callbackBody())

        val claimed = worker.claim().single()

        val row = inboxRows().single()
        assertEquals("PROCESSING", row["status"])
        assertEquals(claimed.claimToken, row["claim_token"])
        assertEquals(1, row["attempt"])
        assertNotNull(row["claimed_by"])
        val lease = Duration.between((row["claimed_at"] as Timestamp).toInstant(), (row["locked_until"] as Timestamp).toInstant())
        assertEquals(Duration.ofMinutes(5), lease)
    }

    @Test
    fun `여러 워커가 동시에 선점해도 한 행은 한 워커만 갖는다`() {
        repeat(40) { postCallback(callbackBody(eventId = "event-$it")) }

        val claims = runConcurrently(8) { inbox.claim(UUID.randomUUID(), "worker-$it", Duration.ofMinutes(5), 10) }
            .map { it.getOrThrow() }

        val ids = claims.flatten().map { it.id }
        assertEquals(40, ids.size)
        assertEquals(40, ids.toSet().size)
        // 행에 남은 토큰이 그 행을 가져간 워커의 토큰과 같다.
        val tokenById = inboxRows().associate { it["id"] as Long to it["claim_token"] }
        assertTrue(claims.flatten().all { tokenById[it.id] == it.claimToken })
    }

    @Test
    fun `리스가 남은 행은 다시 선점되지 않는다`() {
        postCallback(callbackBody())

        assertEquals(1, worker.claim().size)
        assertEquals(0, worker.claim().size)
    }

    // ---- 완료 기준 6 (C-6, C-7, X-6)

    @Test
    fun `리스가 지난 행을 다른 워커가 다시 선점하면 늦게 돌아온 워커의 적용은 롤백된다`() {
        val paymentId = unknownPaymentWithCallback()
        val slow = worker.claim().single()
        expireLeases()
        val fast = worker.claim().single()
        assertNotEquals(slow.claimToken, fast.claimToken)
        assertEquals(2, fast.attempt)

        // 늦은 워커가 PG 를 조회하고 적용하려 한다. 완료 표시가 거부되고 결제 적용도 되돌려진다.
        assertFalse(worker.process(slow))
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))
        val row = inboxRows().single()
        assertEquals("PROCESSING", row["status"])
        assertEquals(fast.claimToken, row["claim_token"])

        // 지금 선점을 가진 워커는 끝낼 수 있다.
        assertTrue(worker.process(fast))
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertEquals(listOf("DONE"), inboxStatuses())
        assertInvariantsHold()
    }

    @Test
    fun `이미 끝난 행에 대한 늦은 완료 표시도 거부된다`() {
        val paymentId = unknownPaymentWithCallback()
        val slow = worker.claim().single()
        expireLeases()
        assertEquals(1, worker.processOnce())
        val processedAt = inboxRows().single()["processed_at"]

        assertFalse(worker.process(slow))

        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertEquals("DONE" to processedAt, inboxRows().single().let { it["status"] to it["processed_at"] })
    }

    // ---- 완료 기준 7 (C-8)

    @Test
    fun `PG 조회가 실패하면 RETRY 로 두고 간격을 늘려 다시 시도한다`() {
        val paymentId = unknownPaymentWithCallback(
            step(operation = "QUERY", onCall = 1, responseFault = "SERVER_ERROR"),
            step(operation = "QUERY", onCall = 2, responseFault = "SERVER_ERROR"),
        )

        assertEquals(0, worker.processOnce())
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))
        assertEquals("RETRY", inboxRows().single()["status"])
        assertNotNull(inboxRows().single()["last_error"])
        assertNull(inboxRows().single()["processed_at"])
        assertEquals(2_000, retryDelayMs())

        // 아직 때가 되지 않았으면 집지 않는다.
        assertEquals(0, worker.claim().size)

        makeDue()
        assertEquals(0, worker.processOnce())
        assertEquals(4_000, retryDelayMs())

        makeDue()
        assertEquals(1, worker.processOnce())
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertEquals("DONE" to 3, inboxRows().single().let { it["status"] to it["attempt"] })
    }

    @Test
    fun `재시도 한도를 넘으면 DEAD 로 두고 결제를 실패로 만들지 않는다`() {
        val paymentId = unknownPaymentWithCallback(
            *(1..3).map { step(operation = "QUERY", onCall = it, responseFault = "SERVER_ERROR") }.toTypedArray(),
        )

        repeat(3) {
            worker.processOnce()
            makeDue()
        }

        assertEquals("DEAD" to 3, inboxRows().single().let { it["status"] to it["attempt"] })
        assertEquals(0, worker.claim().size)
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))

        // 콜백을 포기해도 복구가 확정한다.
        recovery.recoverOnce()
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
    }

    /** 마지막 시도 뒤 다음 시도까지의 간격 */
    private fun retryDelayMs(): Long =
        jdbc.sql(
            """
            SELECT round(EXTRACT(EPOCH FROM (next_attempt_at - claimed_at)))::bigint * 1000 FROM pg_callback_inbox
            """.trimIndent(),
        ).query(Long::class.java).single()

    // ---- 완료 기준 9 (X-4)

    @Test
    fun `PG 응답 적용과 콜백 적용이 동시에 와도 결제 전이는 한 번이다`() {
        // PG 는 처리하자마자 콜백을 보내고 응답은 300ms 늦게 준다. 콜백이 응답보다 먼저 도착한다.
        (1L..5L).forEach { pgScenario(it, step(responseDelayMs = 300)) }
        val stop = AtomicBoolean()
        val polling = Thread {
            while (!stop.get()) {
                worker.processOnce()
                Thread.sleep(5)
            }
        }.apply { start() }

        val results = try {
            runConcurrently(5) { index -> pay(orderId = "order-$index", cardAmount = 1_000) }.map { it.getOrThrow() }
        } finally {
            pgMock.awaitCallbacksDelivered()
            await { inboxStatuses().all { it == "DONE" } }
            stop.set(true)
            polling.join()
        }

        assertEquals(List(5) { "APPROVED" }, results.map { it.paymentStatus })
        assertEquals(5, inboxRows().size)
        // 콜백이 먼저 승인으로 바꿨고, 뒤에 온 응답 적용은 아무것도 바꾸지 않았다.
        val changedBeforeResponse = jdbc.sql(
            """
            SELECT count(*) FROM payment p
            JOIN payment_attempt a ON a.payment_id = p.id AND a.operation = 'APPROVE'
            WHERE p.status = 'APPROVED' AND p.status_changed_at < a.created_at
            """.trimIndent(),
        ).query(Long::class.java).single()
        assertEquals(5, changedBeforeResponse)
        assertEquals(5_000, pgLedger()["approvedAmount"])
        assertInvariantsHold()
    }

    // ---- 완료 기준 10 (X-7)

    @Test
    fun `취소 콜백이 승인 콜백보다 먼저 와도 최종 상태는 PG 의 현재 상태와 같다`() {
        // 승인 콜백을 1.5초 늦춘다. 그 사이 PG 에서 취소하면 취소 콜백이 먼저 도착한다.
        pgScenario(1, step(callbackDelayMs = 1_500))
        val paymentId = pay(cardAmount = 7_000).paymentId
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        cancelAtPg(repository.findById(paymentId)!!.pgTransactionKey!!)
        await { inboxRows().size == 1 }
        assertTrue((inboxRows().single()["payload"] as String).contains("\"CANCELED\""))

        assertEquals(1, worker.processOnce())
        assertEquals(PaymentStatus.CANCELED, statusOf(paymentId))

        // 늦은 승인 콜백이 도착한다. PG 의 현재 상태는 여전히 취소다.
        pgMock.awaitCallbacksDelivered()
        assertEquals(2, inboxRows().size)
        assertTrue((inboxRows().last()["payload"] as String).contains("\"APPROVED\""))
        assertEquals(1, worker.processOnce())

        assertEquals(PaymentStatus.CANCELED, statusOf(paymentId))
        assertEquals("CANCELED", getPayment(paymentId).paymentStatus)
        assertEquals(0, pgLedger()["approvedAmount"])
        assertEquals(listOf("DONE", "DONE"), inboxStatuses())
        assertInvariantsHold()
    }

    @Test
    fun `승인 콜백과 취소 콜백을 한 번에 처리해도 최종 상태는 취소다`() {
        val paymentId = pay(cardAmount = 7_000).paymentId
        cancelAtPg(repository.findById(paymentId)!!.pgTransactionKey!!)
        pgMock.awaitCallbacksDelivered()
        assertEquals(2, inboxRows().size)

        assertEquals(2, worker.processOnce())

        assertEquals(PaymentStatus.CANCELED, statusOf(paymentId))
        assertInvariantsHold()
    }
}
