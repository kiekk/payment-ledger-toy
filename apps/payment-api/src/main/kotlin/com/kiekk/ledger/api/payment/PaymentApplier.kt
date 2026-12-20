package com.kiekk.ledger.api.payment

import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

/**
 * PG 에서 알아낸 결과를 결제에 적용하는 단 하나의 함수.
 * 응답으로 알았든 복구(조회)로 알았든 여기를 지난다. 먼저 온 쪽만 상태를 바꾸고 나머지는 아무것도 하지 않는다.
 */
@Component
class PaymentApplier(
    private val repository: PaymentRepository,
) {

    /** 이번 호출이 상태를 바꿨으면 true. 상태 전이에 딸린 기록(5단계의 원장)은 true 일 때만 같은 트랜잭션에서 한다 */
    @Transactional
    fun apply(paymentId: Long, outcome: PaymentOutcome): Boolean = when (outcome) {
        is PaymentOutcome.Approved -> repository.transition(
            id = paymentId,
            from = PaymentStatus.UNSETTLED,
            to = PaymentStatus.APPROVED,
            pgTransactionKey = outcome.pgTransactionKey,
        )

        is PaymentOutcome.Failed -> repository.transition(
            id = paymentId,
            from = PaymentStatus.UNSETTLED,
            to = PaymentStatus.FAILED,
            failureReason = outcome.reason,
        )

        // 환불 요청(5단계) 없이도 PG 의 취소가 확인되면 따라간다. PG 의 현재 상태가 기준이다.
        is PaymentOutcome.Canceled -> repository.transition(
            id = paymentId,
            from = PaymentStatus.CANCELABLE,
            to = PaymentStatus.CANCELED,
            pgTransactionKey = outcome.pgTransactionKey,
        )

        // "모름"은 아직 아무 결과도 적용되지 않은 결제에만 적는다. 이미 확정된 결제를 되돌리지 않는다.
        PaymentOutcome.Unknown -> repository.transition(
            id = paymentId,
            from = setOf(PaymentStatus.REQUESTED),
            to = PaymentStatus.UNKNOWN,
        )
    }
}
