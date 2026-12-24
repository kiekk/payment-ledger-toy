package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.ServerInstance
import com.kiekk.ledger.api.metrics.LedgerMetrics
import com.kiekk.ledger.api.payment.PaymentApplier
import com.kiekk.ledger.api.queue.QueueStatus
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@ConfigurationProperties("ledger.callback.worker")
data class CallbackWorkerProperties(
    /** false 면 신호도 폴링도 처리하지 않는다. 테스트가 워커를 직접 부를 때 쓴다 */
    val enabled: Boolean = true,
    val pollInterval: Duration = Duration.ofSeconds(5),
    /** 선점이 유효한 시간. 처리 한 번(PG 조회 타임아웃 포함)보다 충분히 길어야 한다 */
    val lease: Duration = Duration.ofMinutes(5),
    /** 이만큼 시도하고도 PG 조회가 안 되면 DEAD 로 둔다 */
    val maxAttempts: Int = 5,
    /** 다시 시도하기까지의 간격. 시도할 때마다 두 배가 된다 */
    val backoffBase: Duration = Duration.ofSeconds(2),
    val batchSize: Int = 20,
    /** 선점한 묶음을 동시에 처리하는 스레드 수. 1 이면 선점한 순서대로 하나씩 처리한다 */
    val concurrency: Int = 1,
    /** 종료할 때, 신호로 시작한 처리가 끝나기를 기다리는 시간 */
    val shutdownWait: Duration = Duration.ofSeconds(20),
)

/**
 * 수신함의 콜백을 선점해서 처리한다. 콜백을 보고 무엇을 적용할지는 [CallbackResolver] 가 판단한다.
 */
@Component
class CallbackWorker(
    private val inbox: CallbackInboxRepository,
    private val resolver: CallbackResolver,
    private val applier: PaymentApplier,
    private val transaction: TransactionTemplate,
    private val properties: CallbackWorkerProperties,
    private val server: ServerInstance,
    private val metrics: LedgerMetrics,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val signalExecutor = Executors.newSingleThreadExecutor { Thread(it, "callback-signal").apply { isDaemon = true } }
    private val signaled = AtomicBoolean()
    private val pool = if (properties.concurrency > 1) {
        Executors.newFixedThreadPool(properties.concurrency) { Thread(it, "callback-worker").apply { isDaemon = true } }
    } else {
        null
    }

    /** 수신 직후에 부른다. 신호가 몰려도 처리는 하나씩만 예약한다 */
    fun signal() {
        if (!properties.enabled || server.stopping || !signaled.compareAndSet(false, true)) return
        signalExecutor.execute {
            signaled.set(false)
            runCatching { processOnce() }.onFailure { log.warn("콜백 처리 실패(신호) : {}", it.toString()) }
        }
    }

    /** 선점할 수 있는 만큼 선점해서 처리한다. 완료(DONE)한 수를 돌려준다 */
    fun processOnce(): Int {
        val claimed = claim()
        val pool = pool ?: return claimed.count(::processClaimed)
        return claimed.map { callback -> pool.submit<Boolean> { processClaimed(callback) } }.count { it.get() }
    }

    private fun processClaimed(callback: ClaimedCallback): Boolean {
        // 종료가 시작됐으면 하던 건까지만 끝내고 나머지는 돌려놓는다. 리스가 지나기를 기다리지 않고 다른 서버가 바로 집는다.
        if (server.stopping) {
            inbox.queue.release(callback, Duration.ZERO)
            return false
        }
        return runCatching { process(callback) }
            // 예외도 일시 실패로 센다. 이 기록마저 실패하면 행은 PROCESSING 으로 남고, 리스가 지나면 다시 선점된다.
            .recoverCatching {
                log.warn("콜백 처리 실패 inboxId={} : {}", callback.id, it.toString())
                retryOrGiveUp(callback, it.toString())
            }
            .onFailure { log.warn("콜백 실패 기록 실패 inboxId={} : {}", callback.id, it.toString()) }
            .getOrDefault(false)
    }

    fun claim(): List<ClaimedCallback> =
        if (server.stopping) emptyList() else inbox.claim(server.id, properties.lease, properties.batchSize)

    /** 선점한 콜백 하나를 처리한다. 완료(DONE)했으면 true 다 */
    fun process(callback: ClaimedCallback): Boolean {
        // 트랜잭션 밖에서 PG 를 부른다.
        val resolved = when (val resolution = resolver.resolve(callback.pgVendor, callback.payload)) {
            is CallbackResolution.Resolved -> resolution
            is CallbackResolution.Rejected -> return fail(callback, resolution.reason)
            is CallbackResolution.Retry -> return retryOrGiveUp(callback, resolution.cause)
            CallbackResolution.VendorBlocked -> {
                inbox.queue.release(callback, properties.backoffBase)
                return false
            }
        }

        // 결제 적용과 완료 표시가 한 트랜잭션이다. 완료 표시가 거부되면(내 선점이 아니면) 적용도 되돌린다.
        val done = transaction.execute { status ->
            applier.apply(resolved.paymentId, resolved.outcome)
            inbox.queue.finish(callback, QueueStatus.DONE).also { if (!it) status.setRollbackOnly() }
        }
        if (!done) {
            metrics.claimTokenMismatch(LedgerMetrics.CALLBACK)
            log.warn("선점 토큰 불일치로 롤백 inboxId={} (리스가 지나 다른 워커가 가져갔다)", callback.id)
        }
        return done
    }

    /** 영구 실패: 다시 해도 결과가 같다 */
    private fun fail(callback: ClaimedCallback, reason: String): Boolean {
        inbox.queue.fail(callback, reason)
        return false
    }

    /** 일시 실패 */
    private fun retryOrGiveUp(callback: ClaimedCallback, cause: String): Boolean {
        inbox.queue.retryOrGiveUp(callback, cause, properties.maxAttempts, properties.backoffBase)
        return false
    }

    @PreDestroy
    fun shutdown() {
        // 신호로 시작한 처리가 하던 건을 끝낼 때까지 기다린다.
        signalExecutor.shutdown()
        signalExecutor.awaitTermination(properties.shutdownWait.toMillis(), TimeUnit.MILLISECONDS)
        pool?.shutdown()
    }
}

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty("ledger.callback.worker.enabled", havingValue = "true", matchIfMissing = true)
// 메모리 큐 방식은 수신함을 훑지 않는다. 큐에 넣은 행만 처리한다.
@ConditionalOnExpression("'\${ledger.callback.transport:DB_QUEUE}' != 'MEMORY_QUEUE'")
class CallbackPollingScheduler(
    private val worker: CallbackWorker,
) {
    /** 신호를 잃었거나, 다시 시도할 때가 됐거나, 리스가 지난 행을 집는다 */
    @Scheduled(fixedDelayString = "\${ledger.callback.worker.poll-interval:5s}")
    fun run() {
        worker.processOnce()
    }
}
