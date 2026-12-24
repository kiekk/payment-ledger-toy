package com.kiekk.ledger.api.payment

import com.kiekk.ledger.api.callback.afterCommit
import com.kiekk.ledger.api.metrics.LedgerMetrics
import com.kiekk.ledger.api.sideeffect.SideEffectRepository
import com.kiekk.ledger.api.sideeffect.SideEffectType
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

/**
 * PG 에서 알아낸 결과를 결제에 적용하는 단 하나의 함수.
 * 응답, 콜백, 복구, 부수효과가 모두 여기를 지난다. 먼저 온 쪽만 상태를 바꾸고 나머지는 아무것도 하지 않는다.
 *
 * 상태 전이는 조건부 UPDATE 이고, 포인트 원장은 전이에 성공한 쪽만 같은 트랜잭션에서 기록한다.
 * 그래서 같은 결과가 몇 번, 어느 경로로 와도 원장은 한 줄이다.
 */
@Component
class PaymentApplier(
    private val repository: PaymentRepository,
    private val points: PaymentPoints,
    private val sideEffects: SideEffectRepository,
    private val metrics: LedgerMetrics,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 이번 호출이 상태를 바꿨으면 true */
    @Transactional
    fun apply(paymentId: Long, outcome: PaymentOutcome): Boolean = when (outcome) {
        is PaymentOutcome.Approved -> {
            val changed = settle(paymentId, PaymentStatus.APPROVED, pgTransactionKey = outcome.pgTransactionKey)
            if (changed) points.capture(find(paymentId)) else cancelIfApprovedTooLate(paymentId)
            changed
        }

        is PaymentOutcome.Failed -> {
            val changed = settle(paymentId, PaymentStatus.FAILED, failureReason = outcome.reason)
            if (changed) points.release(find(paymentId))
            changed
        }

        // 환불 요청이 없었어도 PG 의 취소가 확인되면 따라간다. PG 의 현재 상태가 기준이다.
        is PaymentOutcome.Canceled -> when {
            repository.transition(paymentId, PaymentStatus.CAPTURED, PaymentStatus.CANCELED, pgTransactionKey = outcome.pgTransactionKey) -> {
                points.refund(find(paymentId))
                true
            }
            // 승인을 적용하기도 전에 취소가 확인됐다. 승인됐다가 취소된 것이므로 확정과 환불을 함께 남긴다.
            settle(paymentId, PaymentStatus.CANCELED, pgTransactionKey = outcome.pgTransactionKey) -> {
                val payment = find(paymentId)
                points.capture(payment)
                points.refund(payment)
                true
            }
            else -> false
        }

        // "모름"은 아직 아무 결과도 적용되지 않은 결제에만 적는다. 이미 확정된 결제를 되돌리지 않는다. 보류는 그대로 둔다.
        PaymentOutcome.Unknown -> repository.transition(paymentId, setOf(PaymentStatus.REQUESTED), PaymentStatus.UNKNOWN)
    }

    /**
     * 아직 확정되지 않은 결제를 [to] 로 확정한다. 바꿨으면 true 다.
     * UNKNOWN 이던 결제면 확정까지 걸린 시간을 지표에 남긴다. 이 트랜잭션이 롤백되면 남기지 않는다.
     */
    private fun settle(paymentId: Long, to: PaymentStatus, pgTransactionKey: String? = null, failureReason: String? = null): Boolean {
        val previous = repository.transitionFrom(paymentId, PaymentStatus.UNSETTLED, to, pgTransactionKey, failureReason) ?: return false
        if (previous.from == PaymentStatus.UNKNOWN) afterCommit { metrics.unknownSettled(to, previous.stayed) }
        return true
    }

    /**
     * 실패로 확정한 결제에 PG 의 승인이 뒤늦게 확인됐다 (R-4).
     * 결제를 되살리지 않는다. 회원은 이미 실패를 봤고 포인트도 돌려받았다. PG 쪽 승인을 취소하도록 기록한다.
     */
    private fun cancelIfApprovedTooLate(paymentId: Long) {
        val payment = repository.findById(paymentId) ?: return
        if (payment.status != PaymentStatus.FAILED || payment.cardAmount == 0L) return
        if (sideEffects.insertOrRearm(SideEffectType.PG_CANCEL, paymentId)) {
            log.error("실패로 확정한 결제에 PG 승인이 확인됐다. PG 취소를 기록한다 paymentId={}", paymentId)
        }
    }

    private fun find(paymentId: Long): Payment = checkNotNull(repository.findById(paymentId))
}
