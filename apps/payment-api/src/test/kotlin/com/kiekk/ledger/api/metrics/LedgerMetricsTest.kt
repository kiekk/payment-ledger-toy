package com.kiekk.ledger.api.metrics

import com.kiekk.ledger.api.callback.CallbackTestSupport
import com.kiekk.ledger.api.payment.PaymentStatus
import io.micrometer.core.instrument.MeterRegistry
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpStatus
import org.springframework.web.client.RestClient
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Q-4: 가장 오래된 미처리 건의 나이, 선점 토큰 불일치 수, UNKNOWN 이 확정되기까지의 시간.
 * 카운터와 타이머는 다른 테스트와 값을 나눠 쓰므로 늘어난 만큼만 본다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LedgerMetricsTest : CallbackTestSupport() {

    @Autowired
    lateinit var registry: MeterRegistry

    private fun oldestAge(queue: String): Double =
        registry.get("ledger.queue.oldest.unfinished.age").tag("queue", queue).gauge().value()

    private fun mismatches(queue: String): Double =
        registry.get("ledger.queue.claim.token.mismatch").tag("queue", queue).counter().count()

    private fun settled(result: String) = registry.get("ledger.payment.unknown.settle").tag("result", result).timer()

    /** "처리한 뒤 타임아웃"으로 UNKNOWN 인 결제와, PG 가 보낸 승인 콜백 1건이 수신함에 있는 상태 */
    private fun unknownPaymentWithCallback(): Long {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true))
        val paymentId = pay().paymentId
        pgMock.awaitCallbacksDelivered()
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))
        return paymentId
    }

    // ---- 완료 기준 1, 2

    @Test
    fun `콜백 수신함의 가장 오래된 미처리 건의 나이를 읽을 수 있고 그 건이 끝나면 0 이다`() {
        assertEquals(0.0, oldestAge("callback"))

        postCallback(callbackBody())
        jdbc.sql("UPDATE pg_callback_inbox SET received_at = now() - interval '120 seconds'").update()
        assertTrue(oldestAge("callback") in 120.0..125.0)

        // 선점한 동안(PROCESSING)에도 미처리다.
        val claimed = worker.claim().single()
        assertTrue(oldestAge("callback") in 120.0..125.0)

        // 모르는 결제의 콜백이라 FAILED 로 끝난다.
        assertFalse(worker.process(claimed))
        assertEquals(listOf("FAILED"), inboxStatuses())
        assertEquals(0.0, oldestAge("callback"))
    }

    @Test
    fun `부수효과의 가장 오래된 미처리 건의 나이를 읽을 수 있고 그 건이 끝나면 0 이다`() {
        val paymentId = pay().paymentId
        pgMock.awaitCallbacksDelivered()
        assertEquals(0.0, oldestAge("side_effect"))

        cancel(paymentId)
        jdbc.sql("UPDATE side_effect SET created_at = now() - interval '300 seconds'").update()
        assertTrue(oldestAge("side_effect") in 300.0..305.0)

        assertEquals(1, sideEffectWorker.processOnce())
        assertEquals(0.0, oldestAge("side_effect"))
    }

    // ---- 완료 기준 3, 4

    @Test
    fun `콜백의 선점 토큰 불일치는 롤백될 때만 세고 확정 시간은 커밋된 적용만 기록한다`() {
        val paymentId = unknownPaymentWithCallback()
        jdbc.sql("UPDATE payment SET status_changed_at = now() - interval '90 seconds' WHERE id = :id").param("id", paymentId).update()
        val slow = worker.claim().single()
        expireLeases()
        val fast = worker.claim().single()
        val mismatchesBefore = mismatches("callback")
        val countBefore = settled("APPROVED").count()
        val timeBefore = settled("APPROVED").totalTime(TimeUnit.SECONDS)

        // 늦은 워커의 적용은 롤백된다. 불일치는 세고, 확정 시간은 기록하지 않는다.
        assertFalse(worker.process(slow))
        assertEquals(mismatchesBefore + 1, mismatches("callback"))
        assertEquals(countBefore, settled("APPROVED").count())

        // 지금 선점을 가진 워커의 적용은 커밋된다.
        assertTrue(worker.process(fast))
        assertEquals(mismatchesBefore + 1, mismatches("callback"))
        assertEquals(countBefore + 1, settled("APPROVED").count())
        assertTrue(settled("APPROVED").totalTime(TimeUnit.SECONDS) - timeBefore in 90.0..95.0)
        assertInvariantsHold()
    }

    @Test
    fun `부수효과의 선점 토큰 불일치도 센다`() {
        val paymentId = pay().paymentId
        pgMock.awaitCallbacksDelivered()
        cancel(paymentId)
        val slow = sideEffectWorker.claim().single()
        expireLeases("side_effect")
        assertEquals(1, sideEffectWorker.processOnce())
        val before = mismatches("side_effect")

        assertFalse(sideEffectWorker.process(slow))

        assertEquals(before + 1, mismatches("side_effect"))
        assertEquals(PaymentStatus.CANCELED, statusOf(paymentId))
        assertInvariantsHold()
    }

    @Test
    fun `UNKNOWN 을 거치지 않고 확정된 결제는 확정 시간을 기록하지 않는다`() {
        val before = settled("APPROVED").count()

        val paymentId = pay().paymentId

        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertEquals(before, settled("APPROVED").count())
    }

    @Test
    fun `UNKNOWN 이던 결제를 복구가 실패로 확정하면 실패 쪽 타이머에 기록된다`() {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = false))
        val paymentId = pay().paymentId
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))
        ageBy(paymentId, 3_600)
        val before = settled("FAILED").count()

        recovery.recoverOnce()

        assertEquals(PaymentStatus.FAILED, statusOf(paymentId))
        assertEquals(before + 1, settled("FAILED").count())
        assertInvariantsHold()
    }

    // ---- 완료 기준 5

    @Test
    fun `세 지표를 actuator 로 조회할 수 있다`() {
        val client = RestClient.create("http://localhost:$port")

        listOf("ledger.queue.oldest.unfinished.age", "ledger.queue.claim.token.mismatch", "ledger.payment.unknown.settle").forEach { name ->
            val status = client.get().uri("/actuator/metrics/{name}", name).exchange { _, response -> response.statusCode }
            assertEquals(HttpStatus.OK, status, name)
        }
    }
}
