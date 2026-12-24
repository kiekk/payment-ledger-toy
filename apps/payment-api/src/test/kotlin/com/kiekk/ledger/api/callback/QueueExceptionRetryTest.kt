package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.payment.PaymentStatus
import com.kiekk.ledger.api.sideeffect.SideEffectWorkerProperties
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * C-8: 처리 중 예외를 던지는 행도 재시도 한도를 쓰고, 한도를 넘으면 DEAD 로 끝난다.
 * 예외는 워커의 PG 조회 기록이 쓰는 테이블(payment_attempt)의 이름을 잠시 바꿔서 낸다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class QueueExceptionRetryTest : CallbackTestSupport() {

    @Autowired
    lateinit var callbackProperties: CallbackWorkerProperties

    @Autowired
    lateinit var sideEffectProperties: SideEffectWorkerProperties

    private var broken = false

    private fun breakProcessing() {
        jdbc.sql("ALTER TABLE payment_attempt RENAME TO payment_attempt_broken").update()
        broken = true
    }

    @AfterEach
    fun repairProcessing() {
        if (!broken) return
        jdbc.sql("ALTER TABLE payment_attempt_broken RENAME TO payment_attempt").update()
        broken = false
    }

    /** "처리한 뒤 타임아웃"으로 UNKNOWN 인 결제와, PG 가 보낸 승인 콜백 1건이 수신함에 있는 상태 */
    private fun unknownPaymentWithCallback(): Long {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true))
        val paymentId = pay().paymentId
        pgMock.awaitCallbacksDelivered()
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))
        assertEquals(listOf("PENDING"), inboxStatuses())
        return paymentId
    }

    private fun retryDelayMs(table: String): Long =
        jdbc.sql("SELECT round(EXTRACT(EPOCH FROM (next_attempt_at - claimed_at)))::bigint * 1000 FROM $table")
            .query(Long::class.java).single()

    // ---- 완료 기준 1

    @Test
    fun `콜백 처리 중 예외가 나면 그 행은 PROCESSING 으로 남지 않고 RETRY 가 된다`() {
        unknownPaymentWithCallback()
        breakProcessing()

        assertEquals(0, worker.processOnce())

        val row = inboxRows().single()
        assertEquals("RETRY" to 1, row["status"] to row["attempt"])
        assertNotNull(row["last_error"])
        assertEquals(callbackProperties.backoffBase.toMillis(), retryDelayMs("pg_callback_inbox"))
    }

    // ---- 완료 기준 2, 5

    @Test
    fun `콜백 처리의 예외가 한도만큼 반복되면 DEAD 가 되고 결제는 복구가 확정한다`() {
        val paymentId = unknownPaymentWithCallback()
        breakProcessing()

        repeat(callbackProperties.maxAttempts) {
            worker.processOnce()
            makeDue()
        }

        assertEquals("DEAD" to callbackProperties.maxAttempts, inboxRows().single().let { it["status"] to it["attempt"] })
        assertEquals(0, worker.claim().size)
        // 콜백을 포기해도 결제를 실패로 만들지 않는다.
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))

        repairProcessing()
        assertEquals(1, recovery.recoverOnce())
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertInvariantsHold()
    }

    // ---- 완료 기준 3

    @Test
    fun `예외의 원인이 한도 전에 사라지면 다음 시도에서 처리되어 결제를 확정한다`() {
        val paymentId = unknownPaymentWithCallback()
        breakProcessing()
        repeat(2) {
            worker.processOnce()
            makeDue()
        }
        repairProcessing()

        assertEquals(1, worker.processOnce())

        assertEquals("DONE" to 3, inboxRows().single().let { it["status"] to it["attempt"] })
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertInvariantsHold()
    }

    // ---- 완료 기준 4

    @Test
    fun `부수효과 실행 중 예외가 나면 RETRY 가 되고 한도만큼 반복되면 DEAD 다`() {
        val paymentId = pay().paymentId
        pgMock.awaitCallbacksDelivered()
        cancel(paymentId)
        breakProcessing()

        assertEquals(0, sideEffectWorker.processOnce())

        val first = sideEffects().single()
        assertEquals("RETRY" to 1, first["status"] to first["attempt"])
        assertNotNull(first["last_error"])
        assertEquals(sideEffectProperties.backoffBase.toMillis(), retryDelayMs("side_effect"))

        repeat(sideEffectProperties.maxAttempts - 1) {
            makeDue("side_effect")
            sideEffectWorker.processOnce()
        }

        assertEquals("DEAD" to sideEffectProperties.maxAttempts, sideEffects().single().let { it["status"] to it["attempt"] })
        assertEquals(0, sideEffectWorker.claim().size)
        assertEquals(PaymentStatus.CANCEL_REQUESTED, statusOf(paymentId))
    }
}
