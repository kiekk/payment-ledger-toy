package com.kiekk.ledger.api.payment

import com.kiekk.ledger.api.callback.CallbackUrl
import com.kiekk.ledger.api.pg.PgApproveResult
import com.kiekk.ledger.api.pg.PgCancelResult
import com.kiekk.ledger.api.pg.PgClients
import com.kiekk.ledger.api.pg.PgQueryResult
import com.kiekk.ledger.api.pg.VendorHealth
import org.springframework.stereotype.Component
import java.time.Duration

/**
 * 결제를 맡은 벤더의 PG 를 부르고, 부를 때마다 결과와 걸린 시간을 payment_attempt 에 남긴다.
 * 같은 결과를 벤더 건강 판정에도 넘긴다. "모름"(타임아웃, 5xx, 연결 실패)만 실패로 센다.
 */
@Component
class PgCallRecorder(
    private val pgClients: PgClients,
    private val health: VendorHealth,
    private val repository: PaymentRepository,
    private val callbackUrl: CallbackUrl,
) {

    fun approve(payment: Payment, caller: AttemptCaller): PgApproveResult {
        val startedAt = System.nanoTime()
        val result = pgClients.get(payment.pgVendor).approve(payment.id, payment.orderId, payment.cardAmount, callbackUrl.forVendor(payment.pgVendor))
        val label = when (result) {
            is PgApproveResult.Approved -> "APPROVED"
            is PgApproveResult.Declined -> "DECLINED"
            is PgApproveResult.Unknown -> "UNKNOWN"
        }
        record(payment, AttemptOperation.APPROVE, caller, label, startedAt)
        return result
    }

    fun query(payment: Payment, caller: AttemptCaller): PgQueryResult {
        val startedAt = System.nanoTime()
        val result = pgClients.get(payment.pgVendor).query(payment.id)
        val label = when (result) {
            is PgQueryResult.Approved -> "APPROVED"
            is PgQueryResult.Declined -> "DECLINED"
            is PgQueryResult.Canceled -> "CANCELED"
            PgQueryResult.NotFound -> "NOT_FOUND"
            is PgQueryResult.Unknown -> "UNKNOWN"
        }
        record(payment, AttemptOperation.QUERY, caller, label, startedAt)
        return result
    }

    fun cancel(payment: Payment, transactionKey: String, caller: AttemptCaller): PgCancelResult {
        val startedAt = System.nanoTime()
        val result = pgClients.get(payment.pgVendor).cancel(transactionKey)
        val label = when (result) {
            PgCancelResult.Canceled -> "CANCELED"
            is PgCancelResult.Rejected -> "DECLINED"
            is PgCancelResult.Unknown -> "UNKNOWN"
        }
        record(payment, AttemptOperation.CANCEL, caller, label, startedAt)
        return result
    }

    private fun record(payment: Payment, operation: AttemptOperation, caller: AttemptCaller, result: String, startedAt: Long) {
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        repository.insertAttempt(payment.id, payment.pgVendor, operation, caller, result, elapsedMs)
        health.record(payment.pgVendor, failed = result == "UNKNOWN", elapsed = Duration.ofMillis(elapsedMs))
    }
}
