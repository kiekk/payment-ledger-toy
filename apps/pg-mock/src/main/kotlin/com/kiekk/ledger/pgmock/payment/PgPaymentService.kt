package com.kiekk.ledger.pgmock.payment

import com.kiekk.ledger.pgmock.callback.CallbackDispatcher
import com.kiekk.ledger.pgmock.callback.CallbackEventType
import com.kiekk.ledger.pgmock.config.PgMockProperties
import com.kiekk.ledger.pgmock.fault.FaultDecider
import com.kiekk.ledger.pgmock.fault.FaultPlan
import com.kiekk.ledger.pgmock.fault.MockState
import com.kiekk.ledger.pgmock.fault.Operation
import com.kiekk.ledger.pgmock.fault.ResponseFault
import org.springframework.stereotype.Service
import java.util.UUID

data class ApproveCommand(
    val idempotencyKey: String?,
    val merchantPaymentId: String,
    val merchantOrderId: String,
    val amount: Long,
    val callbackUrl: String?,
)

/** [transaction] 이 null 이면 이번 요청은 처리되지 않았다. [plan] 은 응답을 어떻게 낼지다. */
data class Outcome<T>(
    val plan: FaultPlan,
    val result: T?,
)

sealed interface CancelResult {
    data class Canceled(val transaction: PgTransaction) : CancelResult
    data class NotCancelable(val transaction: PgTransaction) : CancelResult
    data object NotFound : CancelResult
}

@Service
class PgPaymentService(
    private val repository: PgTransactionRepository,
    private val faultDecider: FaultDecider,
    private val callbackDispatcher: CallbackDispatcher,
    private val state: MockState,
    private val properties: PgMockProperties,
) {

    fun approve(command: ApproveCommand): Outcome<PgTransaction> {
        val plan = faultDecider.decide(command.merchantPaymentId, Operation.APPROVE)

        val status = when (plan.responseFault) {
            ResponseFault.NONE -> PgTransactionStatus.APPROVED
            ResponseFault.DECLINE_LIMIT, ResponseFault.DECLINE_INVALID_CARD -> PgTransactionStatus.DECLINED
            ResponseFault.TIMEOUT, ResponseFault.SERVER_ERROR ->
                if (plan.processBeforeFault) PgTransactionStatus.APPROVED else return Outcome(plan, null)
        }
        val declineReason = when (plan.responseFault) {
            ResponseFault.DECLINE_LIMIT -> "LIMIT_EXCEEDED"
            ResponseFault.DECLINE_INVALID_CARD -> "INVALID_CARD"
            else -> null
        }

        command.idempotencyKey?.let(repository::expireIdempotencyKey)
        val created = repository.insertIfAbsent(
            transactionKey = "${properties.vendor}-${UUID.randomUUID()}",
            merchantPaymentId = command.merchantPaymentId,
            merchantOrderId = command.merchantOrderId,
            amount = command.amount,
            status = status,
            declineReason = declineReason,
            idempotencyKey = command.idempotencyKey,
            idempotencyTtl = state.idempotencyTtlOverride ?: properties.idempotencyTtl,
            callbackUrl = command.callbackUrl,
        )
        if (created != null) {
            val eventType =
                if (status == PgTransactionStatus.APPROVED) CallbackEventType.APPROVED else CallbackEventType.DECLINED
            callbackDispatcher.schedule(created, eventType, plan.callback)
            return Outcome(plan, created)
        }

        // 같은 멱등 키의 요청이 이미 처리됐다. 처음 결과를 그대로 돌려주고 콜백은 다시 보내지 않는다.
        val existing = checkNotNull(repository.findByIdempotencyKey(command.idempotencyKey!!)) {
            "멱등 키 충돌인데 기존 행이 없다: ${command.idempotencyKey}"
        }
        return Outcome(plan, existing)
    }

    fun cancel(transactionKey: String): Outcome<CancelResult> {
        val transaction = repository.findByTransactionKey(transactionKey)
            ?: return Outcome(FaultPlan.NORMAL, CancelResult.NotFound)

        val plan = faultDecider.decide(transaction.merchantPaymentId, Operation.CANCEL)
        if (plan.failsResponse && !plan.processBeforeFault) return Outcome(plan, null)

        val canceled = repository.cancelIfApproved(transactionKey)
            ?: return Outcome(plan, CancelResult.NotCancelable(repository.findByTransactionKey(transactionKey)!!))
        callbackDispatcher.schedule(canceled, CallbackEventType.CANCELED, plan.callback)
        return Outcome(plan, CancelResult.Canceled(canceled))
    }

    fun findByTransactionKey(transactionKey: String): Outcome<PgTransaction> {
        val transaction = repository.findByTransactionKey(transactionKey) ?: return Outcome(FaultPlan.NORMAL, null)
        val plan = faultDecider.decide(transaction.merchantPaymentId, Operation.QUERY)
        return Outcome(plan, transaction)
    }

    fun findByMerchantPaymentId(merchantPaymentId: String): Outcome<List<PgTransaction>> {
        val plan = faultDecider.decide(merchantPaymentId, Operation.QUERY)
        return Outcome(plan, repository.findByMerchantPaymentId(merchantPaymentId))
    }
}
