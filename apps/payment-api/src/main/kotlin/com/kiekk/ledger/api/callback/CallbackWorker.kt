package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.ServerInstance
import com.kiekk.ledger.api.metrics.LedgerMetrics
import com.kiekk.ledger.api.payment.PaymentApplier
import com.kiekk.ledger.api.queue.QueueDrainers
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
    /** 워커가 하나일 때 한 번에 선점하는 행 수. 워커가 여럿이면 한 건씩 선점한다 */
    val batchSize: Int = 20,
    /** 처리하는 스레드 수. 스레드는 깨어나면 선점할 행이 없을 때까지 돈다 */
    val concurrency: Int = 3,
    /** 종료할 때, 하던 건이 끝나기를 기다리는 시간 */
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
    private val drainers = QueueDrainers("callback-worker", properties.concurrency, ::drain)

    /** 수신 직후와 주기마다 부른다. 쉬고 있는 스레드를 깨우고 바로 돌아온다. 깨어난 스레드는 선점할 행이 없을 때까지 돈다 */
    fun signal() {
        if (!properties.enabled || server.stopping) return
        drainers.wake()
    }

    /** 선점할 행이 없을 때까지 처리하고 완료(DONE)한 수를 돌려준다. 끝날 때까지 기다린다 */
    fun processOnce(): Int = drainers.drainAndWait()

    /**
     * 선점할 행이 없을 때까지 선점해 처리한다.
     * 워커가 하나면 한 묶음씩 선점해 순서대로 처리한다.
     * 워커가 여럿이면 한 건씩 선점한다. 묶음으로 선점하면 느린 한 건 뒤에 선점해 둔 행들이 다른 스레드가 놀아도 기다린다.
     */
    private fun drain(): Int {
        val limit = if (properties.concurrency == 1) properties.batchSize else 1
        val timing = Timing()
        var done = 0
        while (true) {
            val claimed = timing.claim { claim(limit) }
            if (claimed.isEmpty()) break
            done += claimed.count { timing.item { processClaimed(it) } }
        }
        timing.log()
        return done
    }

    /** 측정용. 스레드 하나가 한 번 도는 동안의 선점 횟수와 시간, 전체 시간, 건별 처리 시간의 합과 최댓값을 DEBUG 로 남긴다 */
    private inner class Timing {
        private val startedAt = System.nanoTime()
        private var claims = 0
        private var claimNanos = 0L
        private var items = 0
        private var itemNanos = 0L
        private var itemMaxNanos = 0L

        fun claim(block: () -> List<ClaimedCallback>): List<ClaimedCallback> {
            val claimStartedAt = System.nanoTime()
            return block().also {
                claims++
                claimNanos += System.nanoTime() - claimStartedAt
            }
        }

        fun item(block: () -> Boolean): Boolean {
            val itemStartedAt = System.nanoTime()
            return block().also {
                val elapsed = System.nanoTime() - itemStartedAt
                items++
                itemNanos += elapsed
                itemMaxNanos = maxOf(itemMaxNanos, elapsed)
            }
        }

        fun log() = log.debug(
            "콜백 처리 items={} claims={} claimMs={} wallMs={} itemSumMs={} itemMaxMs={}",
            items, claims, claimNanos / 1_000_000, (System.nanoTime() - startedAt) / 1_000_000, itemNanos / 1_000_000, itemMaxNanos / 1_000_000,
        )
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

    fun claim(limit: Int = properties.batchSize): List<ClaimedCallback> =
        if (server.stopping) emptyList() else inbox.claim(server.id, properties.lease, limit)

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
        drainers.shutdown(properties.shutdownWait)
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
        worker.signal()
    }
}
