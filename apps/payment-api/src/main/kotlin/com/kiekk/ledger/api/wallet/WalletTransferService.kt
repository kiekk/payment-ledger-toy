package com.kiekk.ledger.api.wallet

import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

data class Transfer(val id: Long, val fromWalletId: Long, val toWalletId: Long, val amount: Long)

class WalletNotFoundException(memberId: Long) : RuntimeException("지갑이 없다 memberId=$memberId")

class InsufficientBalanceException : RuntimeException("보낼 수 있는 금액이 모자라다")

/** 같은 멱등 키를 내용이 다른 송금에 다시 썼다 */
class TransferKeyReusedException : RuntimeException("같은 멱등 키로 내용이 다른 송금이 왔다")

@Service
class WalletTransferService(
    private val repository: WalletRepository,
) {

    /**
     * 한 회원의 포인트를 다른 회원에게 보낸다. 두 지갑의 변경과 원장 두 줄이 한 트랜잭션이다.
     *
     * 두 지갑은 항상 지갑 ID 가 작은 것부터 잠근다. 보내는 쪽부터 잠그면 A→B 와 B→A 가 동시에 올 때
     * 서로 상대가 잡은 지갑을 기다려 교착이 난다.
     *
     * 보류된 포인트는 잔액에서 이미 빠져 있다. 그래서 잔액이 곧 보낼 수 있는 금액이다.
     */
    @Transactional
    fun transfer(fromMemberId: Long, toMemberId: Long, amount: Long, idempotencyKey: String): Transfer {
        require(amount > 0) { "송금 금액은 1 이상이어야 한다" }
        require(fromMemberId != toMemberId) { "자기 자신에게 보낼 수 없다" }

        val from = repository.findByMemberId(fromMemberId) ?: throw WalletNotFoundException(fromMemberId)
        val to = repository.findByMemberId(toMemberId) ?: throw WalletNotFoundException(toMemberId)

        // 같은 키의 송금이 진행 중이면 그 트랜잭션이 끝날 때까지 여기서 기다린다. 아직 지갑을 잠그기 전이다.
        val transfer = repository.insertTransferIfAbsent(from.id, to.id, amount, idempotencyKey)
            ?: return checkNotNull(repository.findTransfer(from.id, idempotencyKey)).also {
                if (it.toWalletId != to.id || it.amount != amount) throw TransferKeyReusedException()
            }

        val sender = repository.lockInIdOrder(from.id, to.id).first { it.id == from.id }
        // 모자라면 예외로 트랜잭션을 되돌린다. 위에서 넣은 송금 행도 같이 사라진다.
        if (sender.balance < amount) throw InsufficientBalanceException()

        val refId = transfer.id.toString()
        repository.insertLedgerIfAbsent(from.id, LedgerEntryType.TRANSFER_OUT, -amount, 0, LedgerRefType.TRANSFER, refId)
        repository.insertLedgerIfAbsent(to.id, LedgerEntryType.TRANSFER_IN, amount, 0, LedgerRefType.TRANSFER, refId)
        check(repository.applyDelta(from.id, -amount, 0)) { "잠근 지갑의 잔액이 모자라다 walletId=${from.id}" }
        repository.addBalance(to.id, amount)
        return transfer
    }
}
