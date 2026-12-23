package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.ServerInstance
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@ConfigurationProperties("ledger.callback.memory-queue")
data class CallbackMemoryQueueProperties(
    /** 큐에 둘 수 있는 콜백 수. 넘치면 큐에 넣지 않고 수신함에만 남긴다 */
    val capacity: Int = 1_000,
    /** 큐에서 꺼내 처리하는 스레드 수 */
    val workers: Int = 1,
    /** 종료할 때 큐에 남은 것을 비우는 시간 */
    val drainTimeout: Duration = Duration.ofSeconds(5),
)

/**
 * 비교용. 수신함 테이블에 저장한 뒤 그 행의 ID 를 프로세스 안의 큐에 넣는다. 수신함을 주기적으로 훑지 않는다.
 * 저장은 남지만 "처리할 차례"는 메모리에만 있다. 큐가 가득 찼거나 프로세스가 죽으면 그 행은 수신함에 남은 채
 * 아무도 집지 않는다. 결제는 복구가 PG 조회로 확정한다.
 */
@Component
@ConditionalOnProperty("ledger.callback.transport", havingValue = "MEMORY_QUEUE")
class MemoryQueueCallbackIntake(
    private val inbox: CallbackInboxRepository,
    private val queue: CallbackMemoryQueue,
) : CallbackIntake {
    override fun accept(pgVendor: String, pgEventId: String, pgTransactionKey: String?, payload: String) {
        // 이미 받은 이벤트면 처음 받았을 때 큐에 넣었다.
        val inboxId = inbox.insertIfAbsentReturningId(pgVendor, pgEventId, pgTransactionKey, payload) ?: return

        // 저장이 커밋된 뒤에 넣는다. 큐에 넣지 못해도 저장은 됐으므로 PG 에는 200 을 준다.
        afterCommit { queue.offer(inboxId) }
    }
}

/** 처리할 수신함 행의 ID 를 담는 큐와, 그것을 꺼내 처리하는 스레드 */
@Component
@ConditionalOnProperty("ledger.callback.transport", havingValue = "MEMORY_QUEUE")
class CallbackMemoryQueue(
    private val inbox: CallbackInboxRepository,
    private val worker: CallbackWorker,
    private val server: ServerInstance,
    private val workerProperties: CallbackWorkerProperties,
    private val properties: CallbackMemoryQueueProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val queue = LinkedBlockingQueue<Long>(properties.capacity)
    private val threads = List(properties.workers) { Thread(::run, "callback-memory-$it").apply { isDaemon = true } }

    /** 다시 시도할 때까지 기다리는 행. 이것도 메모리에만 있다 */
    private val retryTimer = Executors.newSingleThreadScheduledExecutor { Thread(it, "callback-memory-retry").apply { isDaemon = true } }
    private val waitingRetry = AtomicInteger()

    @Volatile
    private var closing = false

    @Volatile
    private var drainDeadline = Long.MAX_VALUE

    /** 큐에서 차례를 기다리는 수 */
    val size: Int get() = queue.size

    @PostConstruct
    fun start() {
        threads.forEach { it.start() }
    }

    /** 큐가 가득 찼거나 종료 중이면 넣지 않고 false 다. 그 행은 수신함에 남는다 */
    fun offer(inboxId: Long): Boolean {
        val queued = !closing && queue.offer(inboxId)
        if (!queued) log.warn("콜백을 큐에 넣지 못했다 inboxId={} (큐 {}건, 종료 중 {})", inboxId, queue.size, closing)
        return queued
    }

    private fun run() {
        while (true) {
            if (closing && (queue.isEmpty() || System.nanoTime() >= drainDeadline)) return
            val inboxId = queue.poll(POLL_MS, TimeUnit.MILLISECONDS) ?: continue
            // 여기서 실패한 행은 PROCESSING 으로 남는다. 다시 집는 것이 없다.
            runCatching { handle(inboxId) }.onFailure { log.warn("콜백 처리 실패 inboxId={} : {}", inboxId, it.toString()) }
        }
    }

    private fun handle(inboxId: Long) {
        val claimed = inbox.claimOne(inboxId, server.id, workerProperties.lease) ?: return
        if (worker.process(claimed)) return

        // 다시 시도하기로 했으면 그 시각에 큐에 다시 넣는다.
        val delay = inbox.retryDelayOf(inboxId) ?: return
        waitingRetry.incrementAndGet()
        runCatching {
            retryTimer.schedule(
                {
                    waitingRetry.decrementAndGet()
                    offer(inboxId)
                },
                delay.toMillis(),
                TimeUnit.MILLISECONDS,
            )
        }
    }

    @PreDestroy
    fun close() {
        shutdown()
    }

    /**
     * 새로 받지 않고, 큐에 남은 것을 정해진 시간 동안 비운다. 처리하던 건은 끝까지 기다린다.
     * 비우지 못한 수를 돌려준다. 그 행들은 수신함에 PENDING 이나 RETRY 로 남는다.
     */
    fun shutdown(): Int {
        drainDeadline = System.nanoTime() + properties.drainTimeout.toNanos()
        closing = true
        threads.forEach { it.join() }
        retryTimer.shutdownNow()

        val left = queue.size + waitingRetry.get()
        if (left > 0) {
            log.warn("메모리 큐에 콜백 {}건을 남기고 내려간다. 수신함에 남는다. inboxId={}", left, queue.take(LOGGED_IDS))
        }
        return left
    }

    companion object {
        private const val POLL_MS = 100L
        private const val LOGGED_IDS = 20
    }
}
