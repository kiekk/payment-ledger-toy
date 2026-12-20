package com.kiekk.ledger.api.payment

import com.kiekk.ledger.api.pg.PgApproveResult
import com.kiekk.ledger.api.pg.PgClient
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service

data class PaymentCommand(
    val memberId: Long,
    val idempotencyKey: String,
    val orderId: String,
    val cardAmount: Long,
)

/** 같은 주문에 진행 중이거나 승인된 결제가 이미 있다 */
class OrderAlreadyHasPaymentException(orderId: String) : RuntimeException("주문 $orderId 에 이미 결제가 있다")

@Service
class PaymentService(
    private val repository: PaymentRepository,
    private val pgClient: PgClient,
    private val pgCalls: PgCallRecorder,
    private val applier: PaymentApplier,
) {

    /**
     * 결제를 요청한다. 이 메서드에는 트랜잭션을 걸지 않는다.
     * 결제 행 저장, PG 호출, 결과 적용이 각각 따로 커밋된다. PG 를 기다리는 동안 DB 커넥션을 쥐지 않는다.
     */
    fun request(command: PaymentCommand): Payment {
        val created = try {
            repository.insertIfAbsent(
                memberId = command.memberId,
                idempotencyKey = command.idempotencyKey,
                orderId = command.orderId,
                pointAmount = 0,
                cardAmount = command.cardAmount,
                pgVendor = pgClient.vendor,
            )
        } catch (e: DuplicateKeyException) {
            // 같은 멱등 키의 요청이 동시에 오면 멱등 키 유니크보다 주문 유니크 인덱스에 먼저 걸릴 수 있다.
            // 그때는 주문 충돌이 아니라 같은 요청의 반복이다.
            repository.findByIdempotencyKey(command.memberId, command.idempotencyKey)?.let { return it }
            throw OrderAlreadyHasPaymentException(command.orderId)
        }
        // 같은 멱등 키의 요청이 이미 결제를 만들었다. PG 를 다시 부르지 않고 그 결제를 돌려준다.
            ?: return checkNotNull(repository.findByIdempotencyKey(command.memberId, command.idempotencyKey))

        val outcome = when (val result = pgCalls.approve(created, AttemptCaller.REQUEST)) {
            is PgApproveResult.Approved -> PaymentOutcome.Approved(result.transactionKey)
            is PgApproveResult.Declined -> PaymentOutcome.Failed(result.reason)
            is PgApproveResult.Unknown -> PaymentOutcome.Unknown
        }
        applier.apply(created.id, outcome)

        // 복구가 먼저 확정했을 수도 있으므로 적용한 값이 아니라 현재 상태를 돌려준다.
        return checkNotNull(repository.findById(created.id))
    }

    fun find(memberId: Long, paymentId: Long): Payment? =
        repository.findById(paymentId)?.takeIf { it.memberId == memberId }
}
