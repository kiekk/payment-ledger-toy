package com.kiekk.ledger.api.wallet

import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
class WalletService(
    private val repository: WalletRepository,
) {

    /**
     * 포인트를 충전한다. 같은 멱등 키로 여러 번 불려도 한 번만 충전된다.
     * 원장의 유니크 제약이 멱등을 지킨다: 원장 줄을 넣는 데 성공한 요청만 잔액을 바꾼다.
     */
    @Transactional
    fun charge(memberId: Long, amount: Long, idempotencyKey: String): Wallet {
        require(amount > 0) { "충전 금액은 1 이상이어야 한다" }

        repository.createIfAbsent(memberId)
        val wallet = checkNotNull(repository.findByMemberId(memberId))

        val firstTime = repository.insertLedgerIfAbsent(
            walletId = wallet.id,
            entryType = LedgerEntryType.CHARGE,
            balanceDelta = amount,
            heldDelta = 0,
            refType = LedgerRefType.CHARGE_KEY,
            refId = idempotencyKey,
        )
        if (firstTime) repository.addBalance(wallet.id, amount)

        return checkNotNull(repository.findById(wallet.id))
    }

    @Transactional(readOnly = true)
    fun findByMemberId(memberId: Long): Wallet? = repository.findByMemberId(memberId)
}
