package com.kiekk.ledger.api.payment

import com.kiekk.ledger.api.wallet.LedgerEntryType
import com.kiekk.ledger.api.wallet.LedgerRefType
import com.kiekk.ledger.api.wallet.WalletRepository
import org.springframework.stereotype.Component

/**
 * 결제에 딸린 포인트 이동. 모두 결제 상태를 바꾸는 트랜잭션 안에서 불린다.
 *
 *   보류(HOLD)    잔액 → 보류    결제를 만들 때
 *   확정(CAPTURE) 보류 → 사용    승인됐을 때
 *   해제(RELEASE) 보류 → 잔액    실패했을 때
 *   환불(REFUND)  사용 → 잔액    취소됐을 때
 *
 * 원장 줄을 먼저 넣고, 넣은 쪽만 지갑을 바꾼다. 같은 결제의 같은 이동은 원장의 유니크 제약 때문에 한 번만 된다.
 */
@Component
class PaymentPoints(
    private val wallets: WalletRepository,
) {

    /** 잔액이 모자라거나 지갑이 없으면 false 다. 부른 쪽이 트랜잭션을 되돌려야 한다 */
    fun hold(payment: Payment): Boolean {
        if (payment.pointAmount == 0L) return true
        val wallet = wallets.findByMemberId(payment.memberId) ?: return false
        return move(wallet.id, payment, LedgerEntryType.HOLD, balanceDelta = -payment.pointAmount, heldDelta = payment.pointAmount)
    }

    fun capture(payment: Payment) = mustMove(payment, LedgerEntryType.CAPTURE, balanceDelta = 0, heldDelta = -payment.pointAmount)

    fun release(payment: Payment) =
        mustMove(payment, LedgerEntryType.RELEASE, balanceDelta = payment.pointAmount, heldDelta = -payment.pointAmount)

    fun refund(payment: Payment) = mustMove(payment, LedgerEntryType.REFUND, balanceDelta = payment.pointAmount, heldDelta = 0)

    private fun mustMove(payment: Payment, type: LedgerEntryType, balanceDelta: Long, heldDelta: Long) {
        if (payment.pointAmount == 0L) return
        val wallet = checkNotNull(wallets.findByMemberId(payment.memberId)) { "포인트를 쓴 결제인데 지갑이 없다: ${payment.id}" }
        // 보류한 만큼만 확정·해제하므로 음수가 될 수 없다. 된다면 원장이 이미 어긋난 것이라 트랜잭션을 되돌린다.
        check(move(wallet.id, payment, type, balanceDelta, heldDelta)) { "$type 로 지갑이 음수가 된다: 결제 ${payment.id}" }
    }

    private fun move(walletId: Long, payment: Payment, type: LedgerEntryType, balanceDelta: Long, heldDelta: Long): Boolean {
        val firstTime = wallets.insertLedgerIfAbsent(
            walletId = walletId,
            entryType = type,
            balanceDelta = balanceDelta,
            heldDelta = heldDelta,
            refType = LedgerRefType.PAYMENT,
            refId = payment.id.toString(),
        )
        return !firstTime || wallets.applyDelta(walletId, balanceDelta, heldDelta)
    }
}
