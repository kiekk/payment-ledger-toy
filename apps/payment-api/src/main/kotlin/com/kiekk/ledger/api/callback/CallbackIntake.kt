package com.kiekk.ledger.api.callback

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager

/** 받은 콜백을 쌓아 두는 곳. `ledger.callback.transport` 로 고른다 */
enum class CallbackTransport { DB_QUEUE, KAFKA }

/**
 * 받은 콜백을 잃지 않게 맡긴다. 돌아오면 PG 에 200 을 줘도 된다는 뜻이다.
 * 맡기지 못하면 예외를 던진다. PG 가 다시 보낸다.
 */
interface CallbackIntake {
    fun accept(pgVendor: String, pgEventId: String, pgTransactionKey: String?, payload: String)
}

/** 기본. 수신함 테이블에 넣고 워커를 깨운다 */
@Component
@ConditionalOnProperty("ledger.callback.transport", havingValue = "DB_QUEUE", matchIfMissing = true)
class DbQueueCallbackIntake(
    private val inbox: CallbackInboxRepository,
    private val worker: CallbackWorker,
) : CallbackIntake {
    override fun accept(pgVendor: String, pgEventId: String, pgTransactionKey: String?, payload: String) {
        inbox.insertIfAbsent(pgVendor, pgEventId, pgTransactionKey, payload)

        // 저장이 커밋된 뒤에 워커를 깨운다. 커밋 전에 깨우면 워커가 이 행을 보지 못하고 폴링 주기까지 밀린다.
        // 이 신호는 잃어도 된다. 폴링이 집는다.
        afterCommit { worker.signal() }
    }

    /** 진행 중인 트랜잭션이 있으면 그 커밋 뒤에, 없으면 바로 실행한다 */
    private fun afterCommit(action: () -> Unit) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return action()
        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            override fun afterCommit() = action()
        })
    }
}
