package com.kiekk.ledger.api.payment

import com.kiekk.ledger.api.pg.PgApproveResult
import com.kiekk.ledger.api.pg.VendorRouter
import com.kiekk.ledger.api.sideeffect.SideEffectRepository
import com.kiekk.ledger.api.sideeffect.SideEffectType
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate

data class PaymentCommand(
    val memberId: Long,
    val idempotencyKey: String,
    val orderId: String,
    val cardAmount: Long,
    val pointAmount: Long = 0,
)

/** 같은 주문에 진행 중이거나 승인된 결제가 이미 있다 */
class OrderAlreadyHasPaymentException(orderId: String) : RuntimeException("주문 $orderId 에 이미 결제가 있다")

class InsufficientBalanceException : RuntimeException("포인트 잔액이 모자란다")

/** 모든 벤더가 차단 중이라 새 결제를 받을 수 없다 */
class NoVendorAvailableException : RuntimeException("지금 결제를 받을 수 있는 PG 가 없다")

/** 승인된 결제만 환불할 수 있다 */
class NotRefundableException(status: PaymentStatus) : RuntimeException("환불할 수 없는 상태다: $status")

@Service
class PaymentService(
    private val repository: PaymentRepository,
    private val router: VendorRouter,
    private val pgCalls: PgCallRecorder,
    private val applier: PaymentApplier,
    private val points: PaymentPoints,
    private val sideEffects: SideEffectRepository,
    private val transaction: TransactionTemplate,
) {

    /**
     * 결제를 요청한다. 세 번 따로 커밋한다.
     *   1. 결제 행 저장과 포인트 보류 (한 트랜잭션)
     *   2. PG 호출 (트랜잭션 밖. PG 를 기다리는 동안 DB 커넥션을 쥐지 않는다)
     *   3. 결과 적용 (한 트랜잭션)
     * 2와 3 사이에서 죽으면 결제는 REQUESTED, 포인트는 보류로 남고 복구가 PG 를 조회해 확정하거나 해제한다.
     */
    fun request(command: PaymentCommand): Payment {
        // 벤더는 결제 행을 만들 때 정하고 그 뒤로 바꾸지 않는다. 조회, 취소, 콜백, 대사가 모두 이 벤더로만 간다.
        val vendor = router.pick()
            // 받을 벤더가 없으면 결제 행도 포인트 보류도 만들지 않는다. 이미 만든 결제의 반복 요청이면 그 결제를 돌려준다.
            ?: return repository.findByIdempotencyKey(command.memberId, command.idempotencyKey) ?: throw NoVendorAvailableException()

        val created = try {
            create(command, vendor)
        } catch (e: DuplicateKeyException) {
            // 같은 멱등 키의 요청이 동시에 오면 멱등 키 유니크보다 주문 유니크 인덱스에 먼저 걸릴 수 있다.
            // 그때는 주문 충돌이 아니라 같은 요청의 반복이다.
            repository.findByIdempotencyKey(command.memberId, command.idempotencyKey)?.let { return it }
            throw OrderAlreadyHasPaymentException(command.orderId)
        }
        // 같은 멱등 키의 요청이 이미 결제를 만들었다. PG 를 다시 부르지 않고 그 결제를 돌려준다.
            ?: return checkNotNull(repository.findByIdempotencyKey(command.memberId, command.idempotencyKey))

        if (created.cardAmount > 0) {
            val outcome = when (val result = pgCalls.approve(created, AttemptCaller.REQUEST)) {
                is PgApproveResult.Approved -> PaymentOutcome.Approved(result.transactionKey)
                is PgApproveResult.Declined -> PaymentOutcome.Failed(result.reason)
                is PgApproveResult.Unknown -> PaymentOutcome.Unknown
            }
            applier.apply(created.id, outcome)
        }

        // 콜백이나 복구가 먼저 확정했을 수도 있으므로 적용한 값이 아니라 현재 상태를 돌려준다.
        return checkNotNull(repository.findById(created.id))
    }

    /** 결제 행을 만들고 포인트를 보류한다. 같은 멱등 키의 결제가 이미 있으면 null 이다 */
    private fun create(command: PaymentCommand, vendor: String): Payment? {
        var insufficient = false
        val created = transaction.execute { status ->
            val payment = repository.insertIfAbsent(
                memberId = command.memberId,
                idempotencyKey = command.idempotencyKey,
                orderId = command.orderId,
                pointAmount = command.pointAmount,
                cardAmount = command.cardAmount,
                pgVendor = vendor,
            ) ?: return@execute null

            if (!points.hold(payment)) {
                // 결제를 만들지 않는다. 결제 행과 보류 원장이 함께 사라진다.
                insufficient = true
                status.setRollbackOnly()
                return@execute null
            }
            // 카드로 낼 돈이 없으면 PG 를 부를 일이 없다. 여기서 승인까지 끝낸다.
            if (payment.cardAmount == 0L) applier.apply(payment.id, PaymentOutcome.Approved(pgTransactionKey = null))
            payment
        }
        if (insufficient) throw InsufficientBalanceException()
        return created
    }

    /**
     * 전액 환불을 요청한다. 여기서 PG 를 부르지 않는다.
     * 상태를 CANCEL_REQUESTED 로 바꾸고 "PG 취소를 해야 한다"는 기록을 같은 트랜잭션에 남긴다.
     * PG 호출과 포인트 환불은 부수효과 워커가 커밋 뒤에 한다.
     */
    fun requestCancel(memberId: Long, paymentId: Long): Payment? {
        val payment = find(memberId, paymentId) ?: return null

        transaction.executeWithoutResult {
            val changed = repository.transition(paymentId, setOf(PaymentStatus.APPROVED), PaymentStatus.CANCEL_REQUESTED)
            if (!changed) return@executeWithoutResult
            // 카드로 낸 돈이 없으면 PG 에 취소할 것이 없다. 여기서 환불까지 끝낸다.
            if (payment.cardAmount == 0L) applier.apply(paymentId, PaymentOutcome.Canceled(pgTransactionKey = null))
            else sideEffects.insertIfAbsent(SideEffectType.PG_CANCEL, paymentId)
        }

        // 이미 요청됐거나 취소된 결제는 현재 상태를 그대로 돌려준다. 여러 번 요청해도 결과가 같다.
        val current = checkNotNull(repository.findById(paymentId))
        if (current.status !in setOf(PaymentStatus.CANCEL_REQUESTED, PaymentStatus.CANCELED)) throw NotRefundableException(current.status)
        return current
    }

    fun find(memberId: Long, paymentId: Long): Payment? =
        repository.findById(paymentId)?.takeIf { it.memberId == memberId }
}
