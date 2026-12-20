package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.ServerInstance
import com.kiekk.ledger.api.payment.AttemptCaller
import com.kiekk.ledger.api.payment.PaymentApplier
import com.kiekk.ledger.api.payment.PaymentOutcome
import com.kiekk.ledger.api.payment.PaymentRepository
import com.kiekk.ledger.api.payment.PgCallRecorder
import com.kiekk.ledger.api.pg.PgQueryResult
import com.kiekk.ledger.api.pg.VendorHealth
import com.kiekk.ledger.api.queue.QueueStatus
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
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
    /** 종료할 때, 신호로 시작한 처리가 끝나기를 기다리는 시간 */
    val shutdownWait: Duration = Duration.ofSeconds(20),
)

/**
 * 수신함의 콜백을 선점해서 처리한다.
 *
 * 콜백에 적힌 내용은 적용하지 않는다. 콜백은 "이 결제를 확인해 보라"는 신호로만 쓰고,
 * PG 를 조회해서 얻은 현재 상태를 적용 함수에 넘긴다. 그래서 위조된 콜백이 결제를 바꾸지 못하고,
 * 콜백의 순서가 뒤바뀌어도 결과가 같다.
 */
@Component
class CallbackWorker(
    private val inbox: CallbackInboxRepository,
    private val payments: PaymentRepository,
    private val pgCalls: PgCallRecorder,
    private val applier: PaymentApplier,
    private val health: VendorHealth,
    private val transaction: TransactionTemplate,
    private val jsonMapper: JsonMapper,
    private val properties: CallbackWorkerProperties,
    private val server: ServerInstance,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val signalExecutor = Executors.newSingleThreadExecutor { Thread(it, "callback-signal").apply { isDaemon = true } }
    private val signaled = AtomicBoolean()

    /** 수신 직후에 부른다. 신호가 몰려도 처리는 하나씩만 예약한다 */
    fun signal() {
        if (!properties.enabled || server.stopping || !signaled.compareAndSet(false, true)) return
        signalExecutor.execute {
            signaled.set(false)
            runCatching { processOnce() }.onFailure { log.warn("콜백 처리 실패(신호) : {}", it.toString()) }
        }
    }

    /** 선점할 수 있는 만큼 선점해서 처리한다. 완료(DONE)한 수를 돌려준다 */
    fun processOnce(): Int = claim().count { callback ->
        // 종료가 시작됐으면 하던 건까지만 끝내고 나머지는 돌려놓는다. 리스가 지나기를 기다리지 않고 다른 서버가 바로 집는다.
        if (server.stopping) {
            inbox.queue.release(callback, Duration.ZERO)
            return@count false
        }
        runCatching { process(callback) }
            // 여기서 실패한 행은 PROCESSING 으로 남고, 리스가 지나면 다시 선점된다.
            .onFailure { log.warn("콜백 처리 실패 inboxId={} : {}", callback.id, it.toString()) }
            .getOrDefault(false)
    }

    fun claim(): List<ClaimedCallback> =
        if (server.stopping) emptyList() else inbox.claim(server.id, properties.lease, properties.batchSize)

    /** 선점한 콜백 하나를 처리한다. 완료(DONE)했으면 true 다 */
    fun process(callback: ClaimedCallback): Boolean {
        // 콜백을 보낸 벤더가 차단 중이면 조회해도 답이 없다. 시도로 세지 않고 돌려놓는다.
        if (!health.allows(callback.pgVendor)) {
            inbox.queue.release(callback, properties.backoffBase)
            return false
        }
        val paymentId = runCatching { jsonMapper.readTree(callback.payload)["merchantPaymentId"].asString().toLong() }
            .getOrElse { return fail(callback, "BAD_PAYLOAD") }
        val payment = payments.findById(paymentId)?.takeIf { it.pgVendor == callback.pgVendor }
            ?: return fail(callback, "PAYMENT_NOT_FOUND")

        // 트랜잭션 밖에서 PG 를 부른다.
        val outcome = when (val result = pgCalls.query(payment, AttemptCaller.CALLBACK)) {
            is PgQueryResult.Approved -> PaymentOutcome.Approved(result.transactionKey)
            is PgQueryResult.Declined -> PaymentOutcome.Failed(result.reason)
            is PgQueryResult.Canceled -> PaymentOutcome.Canceled(result.transactionKey)

            // 콜백은 왔는데 PG 에는 그런 결제가 없다. 결제를 건드리지 않는다. 확정은 복구의 기한 규칙이 한다.
            PgQueryResult.NotFound -> return fail(callback, "PG_NO_RECORD")

            is PgQueryResult.Unknown -> return retryOrGiveUp(callback, result.cause)
        }

        // 결제 적용과 완료 표시가 한 트랜잭션이다. 완료 표시가 거부되면(내 선점이 아니면) 적용도 되돌린다.
        val done = transaction.execute { status ->
            applier.apply(payment.id, outcome)
            inbox.queue.finish(callback, QueueStatus.DONE).also { if (!it) status.setRollbackOnly() }
        }
        if (!done) log.warn("선점 토큰 불일치로 롤백 inboxId={} (리스가 지나 다른 워커가 가져갔다)", callback.id)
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
    }
}

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty("ledger.callback.worker.enabled", havingValue = "true", matchIfMissing = true)
class CallbackPollingScheduler(
    private val worker: CallbackWorker,
) {
    /** 신호를 잃었거나, 다시 시도할 때가 됐거나, 리스가 지난 행을 집는다 */
    @Scheduled(fixedDelayString = "\${ledger.callback.worker.poll-interval:5s}")
    fun run() {
        worker.processOnce()
    }
}
