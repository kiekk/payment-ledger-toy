package com.kiekk.ledger.api.wallet

import org.springframework.jdbc.core.simple.JdbcClient

enum class DeductResult {
    DEDUCTED,
    INSUFFICIENT_BALANCE,

    /** 읽은 뒤 다른 트랜잭션이 지갑을 바꿨다. 트랜잭션을 되돌리고 다시 해야 한다 (낙관적 락에서만 나온다) */
    CONFLICT,
}

/**
 * 잔액에서 [amount] 를 빼 보류 금액으로 옮긴다. 이미 열린 트랜잭션 안에서 불린다.
 * 같은 일을 세 방식으로 구현해 비교한다 (W-7).
 */
fun interface DeductionStrategy {
    fun deduct(walletId: Long, amount: Long): DeductResult
}

enum class DeductionStrategyType {
    CONDITIONAL_UPDATE,
    PESSIMISTIC_LOCK,
    OPTIMISTIC_LOCK,
    ;

    fun create(jdbc: JdbcClient): DeductionStrategy = when (this) {
        CONDITIONAL_UPDATE -> ConditionalUpdateDeduction(jdbc)
        PESSIMISTIC_LOCK -> PessimisticLockDeduction(jdbc)
        OPTIMISTIC_LOCK -> OptimisticLockDeduction(jdbc)
    }
}

/** 조건을 UPDATE 문에 넣는다. 읽기와 쓰기가 한 문장이라 사이에 끼어들 틈이 없다. */
class ConditionalUpdateDeduction(private val jdbc: JdbcClient) : DeductionStrategy {

    override fun deduct(walletId: Long, amount: Long): DeductResult {
        val updated = jdbc.sql(
            """
            UPDATE wallet
            SET balance = balance - :amount, held = held + :amount, version = version + 1, updated_at = now()
            WHERE id = :id AND balance >= :amount
            """.trimIndent(),
        ).param("amount", amount).param("id", walletId).update()
        return if (updated == 1) DeductResult.DEDUCTED else DeductResult.INSUFFICIENT_BALANCE
    }
}

/**
 * 행을 잠그고 읽은 뒤 확인하고 쓴다. 같은 지갑의 다른 요청은 잠금이 풀릴 때까지 기다린다.
 *
 * FOR UPDATE 가 아니라 FOR NO KEY UPDATE 로 잠근다. 원장 INSERT 는 외래 키 때문에 지갑 행에
 * FOR KEY SHARE 잠금을 건다. FOR UPDATE 는 그 잠금과 충돌해서, 원장을 먼저 넣은 두 트랜잭션이
 * 서로의 KEY SHARE 가 풀리기를 기다리는 교착 상태가 된다. 키 컬럼을 바꾸지 않으므로 NO KEY 로 충분하다.
 */
class PessimisticLockDeduction(
    private val jdbc: JdbcClient,
    /** 잠금 읽기에 걸린 시간(나노초)을 받는다. 다른 트랜잭션이 잠금을 쥐고 있으면 그만큼 길어진다. 측정이 쓴다 */
    private val onLockAcquired: (Long) -> Unit = {},
) : DeductionStrategy {

    override fun deduct(walletId: Long, amount: Long): DeductResult {
        val startedAt = System.nanoTime()
        val balance = jdbc.sql("SELECT balance FROM wallet WHERE id = :id FOR NO KEY UPDATE")
            .param("id", walletId).query(Long::class.java).single()
        onLockAcquired(System.nanoTime() - startedAt)
        if (balance < amount) return DeductResult.INSUFFICIENT_BALANCE

        jdbc.sql(
            """
            UPDATE wallet
            SET balance = balance - :amount, held = held + :amount, version = version + 1, updated_at = now()
            WHERE id = :id
            """.trimIndent(),
        ).param("amount", amount).param("id", walletId).update()
        return DeductResult.DEDUCTED
    }
}

/** 잠그지 않고 읽은 뒤, 쓸 때 버전이 그대로인지 확인한다. 바뀌었으면 충돌이다. */
class OptimisticLockDeduction(private val jdbc: JdbcClient) : DeductionStrategy {

    override fun deduct(walletId: Long, amount: Long): DeductResult {
        val wallet = jdbc.sql("SELECT * FROM wallet WHERE id = :id")
            .param("id", walletId).query(WalletRepository.MAPPER).single()
        if (wallet.balance < amount) return DeductResult.INSUFFICIENT_BALANCE

        val updated = jdbc.sql(
            """
            UPDATE wallet
            SET balance = balance - :amount, held = held + :amount, version = version + 1, updated_at = now()
            WHERE id = :id AND version = :version
            """.trimIndent(),
        ).param("amount", amount).param("id", walletId).param("version", wallet.version).update()
        return if (updated == 1) DeductResult.DEDUCTED else DeductResult.CONFLICT
    }
}
