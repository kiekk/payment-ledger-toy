package com.kiekk.ledger.api.wallet

import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.atomic.AtomicLong

enum class HoldResult {
    HELD,

    /** 같은 결제 참조의 보류가 이미 있다. 아무것도 바꾸지 않았다 */
    ALREADY_HELD,
    INSUFFICIENT_BALANCE,

    /** 낙관적 락의 재시도 한도를 넘겼다. 아무것도 바꾸지 않았다 */
    CONFLICT,
}

/**
 * 결제에 쓸 포인트를 잔액에서 보류 금액으로 옮긴다.
 * 차감 방식은 [strategy] 가 정하고, 멱등(원장의 유니크 제약)과 재시도는 방식과 무관하게 여기서 한다.
 */
class WalletHoldService(
    private val transactionTemplate: TransactionTemplate,
    private val repository: WalletRepository,
    private val strategy: DeductionStrategy,
    private val maxRetries: Int,
) {
    /** 충돌로 다시 시도한 횟수의 누계 */
    val retryCount = AtomicLong()

    val strategyClass: Class<out DeductionStrategy> get() = strategy.javaClass

    fun hold(walletId: Long, paymentRef: String, amount: Long): HoldResult {
        require(amount > 0) { "보류 금액은 1 이상이어야 한다" }

        var attempt = 0
        while (true) {
            val result = holdOnce(walletId, paymentRef, amount)
            if (result != HoldResult.CONFLICT || attempt >= maxRetries) return result
            attempt++
            retryCount.incrementAndGet()
        }
    }

    private fun holdOnce(walletId: Long, paymentRef: String, amount: Long): HoldResult =
        transactionTemplate.execute { status ->
            // 원장 줄을 먼저 넣어 이 결제의 보류를 맡는다. 같은 참조의 두 번째 요청은 여기서 끝난다.
            val firstTime = repository.insertLedgerIfAbsent(
                walletId = walletId,
                entryType = LedgerEntryType.HOLD,
                balanceDelta = -amount,
                heldDelta = amount,
                refType = LedgerRefType.PAYMENT,
                refId = paymentRef,
            )
            if (!firstTime) return@execute HoldResult.ALREADY_HELD

            when (strategy.deduct(walletId, amount)) {
                DeductResult.DEDUCTED -> HoldResult.HELD
                DeductResult.INSUFFICIENT_BALANCE -> {
                    status.setRollbackOnly()
                    HoldResult.INSUFFICIENT_BALANCE
                }
                DeductResult.CONFLICT -> {
                    status.setRollbackOnly()
                    HoldResult.CONFLICT
                }
            }
        }
}
