package com.kiekk.ledger.api.payment

import java.time.Instant

enum class PaymentStatus {
    /** 결제 행을 만들었고 PG 결과를 아직 적용하지 않았다 */
    REQUESTED,

    /** PG 를 불렀지만 결과를 모른다. 실패가 아니다 */
    UNKNOWN,
    APPROVED,
    FAILED,
    CANCEL_REQUESTED,
    CANCELED,
    ;

    companion object {
        /** 결과가 정해지지 않은 상태. 여기서만 승인이나 실패로 갈 수 있다 */
        val UNSETTLED = setOf(REQUESTED, UNKNOWN)

        /** 승인된 적이 있고 아직 취소되지 않은 상태. 포인트가 확정(사용)돼 있다 */
        val CAPTURED = setOf(APPROVED, CANCEL_REQUESTED)
    }
}

data class Payment(
    val id: Long,
    val memberId: Long,
    val idempotencyKey: String,
    val orderId: String,
    val pointAmount: Long,
    val cardAmount: Long,
    val status: PaymentStatus,
    val pgVendor: String,
    val pgTransactionKey: String?,
    val failureReason: String?,
    val requestedAt: Instant,
    val statusChangedAt: Instant,
)

/** PG 에서 알아낸 결과. 응답, 복구(조회), 나중의 콜백과 대사가 모두 이 타입으로 적용 함수를 부른다 */
sealed interface PaymentOutcome {
    /** [pgTransactionKey] 는 카드 금액이 0 이라 PG 를 부르지 않은 결제에서만 null 이다 */
    data class Approved(val pgTransactionKey: String?) : PaymentOutcome
    data class Failed(val reason: String) : PaymentOutcome

    /** PG 에서 승인됐다가 취소된 것이 확인됐다 */
    data class Canceled(val pgTransactionKey: String?) : PaymentOutcome
    data object Unknown : PaymentOutcome
}

enum class AttemptOperation { APPROVE, CANCEL, QUERY }

enum class AttemptCaller { REQUEST, CALLBACK, RECOVERY, SIDE_EFFECT, RECONCILIATION }
