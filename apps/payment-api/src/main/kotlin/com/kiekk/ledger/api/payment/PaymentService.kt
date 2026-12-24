package com.kiekk.ledger.api.payment

import com.kiekk.ledger.api.pg.PgApproveResult
import com.kiekk.ledger.api.pg.PendingPolicy
import com.kiekk.ledger.api.pg.PgProperties
import com.kiekk.ledger.api.pg.VendorHealth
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

/** 같은 멱등 키를 내용이 다른 요청에 다시 썼다 */
class IdempotencyKeyReusedException : RuntimeException("같은 멱등 키로 내용이 다른 요청이 왔다")

class InsufficientBalanceException : RuntimeException("포인트 잔액이 모자란다")

/** 모든 벤더가 차단 중이라 새 결제를 받을 수 없다 */
class NoVendorAvailableException : RuntimeException("지금 결제를 받을 수 있는 PG 가 없다")

/** 승인된 결제만 환불할 수 있다 */
class NotRefundableException(status: PaymentStatus) : RuntimeException("환불할 수 없는 상태다: $status")

@Service
class PaymentService(
    private val repository: PaymentRepository,
    private val router: VendorRouter,
    private val health: VendorHealth,
    private val pgProperties: PgProperties,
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
            ?: return existing(command) ?: throw NoVendorAvailableException()

        val created = try {
            create(command, vendor)
        } catch (e: DuplicateKeyException) {
            // 같은 멱등 키의 요청이 동시에 오면 멱등 키 유니크보다 주문 유니크 인덱스에 먼저 걸릴 수 있다.
            // 그때는 주문 충돌이 아니라 같은 요청의 반복이다.
            existing(command)?.let { return it }
            retryOnOtherVendor(command, vendor) ?: throw OrderAlreadyHasPaymentException(command.orderId)
        }
        // 같은 멱등 키의 요청이 이미 결제를 만들었다. PG 를 다시 부르지 않고 그 결제를 돌려준다.
            ?: return checkNotNull(existing(command))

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

    /**
     * 같은 멱등 키로 이미 만든 결제. 없으면 null 이다.
     * 주문이나 금액이 다르면 같은 요청의 반복이 아니다. 처음 결과를 돌려주면 다른 요청이 성공한 것처럼 보이므로 거절한다.
     */
    private fun existing(command: PaymentCommand): Payment? =
        repository.findByIdempotencyKey(command.memberId, command.idempotencyKey)?.also {
            val same = it.orderId == command.orderId && it.cardAmount == command.cardAmount && it.pointAmount == command.pointAmount
            if (!same) throw IdempotencyKeyReusedException()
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
     * RETRY_OTHER_VENDOR 정책. 주문의 기존 결제가 차단 중인 벤더에 묶여 결과를 모르는 상태면,
     * 그 결제를 실패로 확정해 포인트 보류를 풀고 [vendor] 로 새 결제를 만든다. 해당하지 않으면 null 이다.
     *
     * 기존 벤더가 실제로는 승인해 두었을 수 있다. 확인하지 않고 실패로 확정하는 것이므로, 같은 트랜잭션에
     * "그 벤더의 승인을 취소해야 한다"는 기록을 남긴다. 벤더가 돌아오면 부수효과 워커가 조회해서 승인이 있으면 취소한다.
     * 그 사이에는 한 주문이 두 벤더에서 승인돼 있을 수 있다. 이 정책이 감수하는 비용이다.
     */
    private fun retryOnOtherVendor(command: PaymentCommand, vendor: String): Payment? {
        if (pgProperties.pendingPolicy != PendingPolicy.RETRY_OTHER_VENDOR) return null
        val stuck = repository.findLiveByOrderId(command.orderId)
            ?.takeIf { it.memberId == command.memberId && it.status == PaymentStatus.UNKNOWN }
            ?.takeIf { it.pgVendor != vendor && !health.allows(it.pgVendor) }
            ?: return null

        return transaction.execute { status ->
            // 같은 주문의 요청이 동시에 와도 이 전이에 성공하는 것은 하나다. 진 쪽은 아무것도 바꾸지 않는다.
            val failed = applier.apply(stuck.id, PaymentOutcome.Failed(RETRIED_ON_OTHER_VENDOR))
            val created = if (failed) create(command, vendor) else null
            if (created == null) status.setRollbackOnly() else sideEffects.insertIfAbsent(SideEffectType.PG_CANCEL, stuck.id)
            created
        }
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

    companion object {
        const val RETRIED_ON_OTHER_VENDOR = "RETRIED_ON_OTHER_VENDOR"
    }
}
