package com.kiekk.ledger.api.sideeffect

import com.kiekk.ledger.api.ServerInstance
import com.kiekk.ledger.api.metrics.LedgerMetrics
import com.kiekk.ledger.api.payment.AttemptCaller
import com.kiekk.ledger.api.payment.PaymentApplier
import com.kiekk.ledger.api.payment.PaymentOutcome
import com.kiekk.ledger.api.payment.PaymentRepository
import com.kiekk.ledger.api.payment.PgCallRecorder
import com.kiekk.ledger.api.pg.PgCancelResult
import com.kiekk.ledger.api.pg.PgQueryResult
import com.kiekk.ledger.api.pg.VendorHealth
import com.kiekk.ledger.api.queue.QueueDrainers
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
import java.time.Duration

@ConfigurationProperties("ledger.side-effect.worker")
data class SideEffectWorkerProperties(
    val enabled: Boolean = true,
    val pollInterval: Duration = Duration.ofSeconds(2),
    val lease: Duration = Duration.ofMinutes(5),
    /** 이만큼 시도하고도 PG 취소가 안 되면 DEAD 로 둔다. 결제는 CANCEL_REQUESTED 로 남는다 */
    val maxAttempts: Int = 8,
    val backoffBase: Duration = Duration.ofSeconds(2),
    /** 워커가 하나일 때 한 번에 선점하는 행 수. 워커가 여럿이면 한 건씩 선점한다 */
    val batchSize: Int = 20,
    /** 처리하는 스레드 수. 스레드는 깨어나면 선점할 행이 없을 때까지 돈다 */
    val concurrency: Int = 3,
    /** 종료할 때, 하던 건이 끝나기를 기다리는 시간 */
    val shutdownWait: Duration = Duration.ofSeconds(20),
)

/**
 * 기록해 둔 PG 취소를 실행한다. 두 경우에 쓰인다.
 * - 환불: 결제가 CANCEL_REQUESTED 다. PG 취소가 확정되면 CANCELED 로 바꾸고 포인트를 돌려준다.
 * - 늦은 승인: 결제를 실패로 확정한 뒤 PG 의 승인이 확인됐다. PG 쪽 승인만 취소하고 결제는 FAILED 그대로다.
 *
 * 취소를 부르기 전에 항상 조회한다. 지난 시도의 취소가 "처리됐는데 응답만 못 받은" 경우일 수 있기 때문이다.
 */
@Component
class SideEffectWorker(
    private val sideEffects: SideEffectRepository,
    private val payments: PaymentRepository,
    private val pgCalls: PgCallRecorder,
    private val applier: PaymentApplier,
    private val health: VendorHealth,
    private val transaction: TransactionTemplate,
    private val properties: SideEffectWorkerProperties,
    private val server: ServerInstance,
    private val metrics: LedgerMetrics,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    private val drainers = QueueDrainers("side-effect-worker", properties.concurrency, ::drain)

    /** 주기마다 부른다. 쉬고 있는 스레드를 깨우고 바로 돌아온다 */
    fun wake() {
        if (!server.stopping) drainers.wake()
    }

    /** 선점할 행이 없을 때까지 실행하고 완료(DONE)한 수를 돌려준다. 끝날 때까지 기다린다 */
    fun processOnce(): Int = drainers.drainAndWait()

    /** 워커가 하나면 한 묶음씩, 여럿이면 한 건씩 선점한다. 이유는 콜백 워커와 같다 */
    private fun drain(): Int {
        val limit = if (properties.concurrency == 1) properties.batchSize else 1
        var done = 0
        while (true) {
            val claimed = claim(limit)
            if (claimed.isEmpty()) return done
            done += claimed.count(::processClaimed)
        }
    }

    private fun processClaimed(effect: ClaimedSideEffect): Boolean {
        // 종료가 시작됐으면 하던 건까지만 끝내고 나머지는 돌려놓는다.
        if (server.stopping) {
            sideEffects.queue.release(effect, Duration.ZERO)
            return false
        }
        return runCatching { process(effect) }
            // 예외도 일시 실패로 센다. 이 기록마저 실패하면 행은 PROCESSING 으로 남고, 리스가 지나면 다시 선점된다.
            .recoverCatching {
                log.warn("부수효과 실행 실패 id={} : {}", effect.id, it.toString())
                retryOrGiveUp(effect, it.toString())
            }
            .onFailure { log.warn("부수효과 실패 기록 실패 id={} : {}", effect.id, it.toString()) }
            .getOrDefault(false)
    }

    @PreDestroy
    fun shutdown() {
        drainers.shutdown(properties.shutdownWait)
    }

    fun claim(limit: Int = properties.batchSize): List<ClaimedSideEffect> =
        if (server.stopping) emptyList() else sideEffects.claim(server.id, properties.lease, limit)

    fun process(effect: ClaimedSideEffect): Boolean {
        val payment = payments.findById(effect.paymentId) ?: return fail(effect, "PAYMENT_NOT_FOUND")
        // PG 취소는 승인한 벤더로만 보낸다. 그 벤더가 차단 중이면 복귀할 때까지 시도로 세지 않고 기다린다.
        if (!health.allows(payment.pgVendor)) {
            sideEffects.queue.release(effect, properties.backoffBase)
            return false
        }

        // 트랜잭션 밖에서 PG 를 부른다.
        val canceledKey = when (val state = pgCalls.query(payment, AttemptCaller.SIDE_EFFECT)) {
            is PgQueryResult.Canceled -> state.transactionKey
            is PgQueryResult.Approved -> when (val result = pgCalls.cancel(payment, state.transactionKey, AttemptCaller.SIDE_EFFECT)) {
                PgCancelResult.Canceled -> state.transactionKey
                is PgCancelResult.Rejected -> return fail(effect, result.reason)
                // 취소의 타임아웃도 "모름"이다. 다음 시도에서 조회부터 다시 한다.
                is PgCancelResult.Unknown -> return retryOrGiveUp(effect, result.cause)
            }
            // 취소할 승인이 PG 에 없다.
            is PgQueryResult.Declined, PgQueryResult.NotFound -> return fail(effect, "PG_NOT_APPROVED")
            is PgQueryResult.Unknown -> return retryOrGiveUp(effect, state.cause)
        }

        // PG 취소가 확정된 뒤에만 결제를 바꾸고 포인트를 돌려준다. 완료 표시와 한 트랜잭션이다.
        val done = transaction.execute { status ->
            applier.apply(payment.id, PaymentOutcome.Canceled(canceledKey))
            sideEffects.queue.finish(effect, QueueStatus.DONE).also { if (!it) status.setRollbackOnly() }
        }
        if (!done) {
            metrics.claimTokenMismatch(LedgerMetrics.SIDE_EFFECT)
            log.warn("선점 토큰 불일치로 롤백 sideEffectId={}", effect.id)
        }
        return done
    }

    private fun fail(effect: ClaimedSideEffect, reason: String): Boolean {
        sideEffects.queue.fail(effect, reason)
        return false
    }

    private fun retryOrGiveUp(effect: ClaimedSideEffect, cause: String): Boolean {
        sideEffects.queue.retryOrGiveUp(effect, cause, properties.maxAttempts, properties.backoffBase)
        return false
    }
}

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty("ledger.side-effect.worker.enabled", havingValue = "true", matchIfMissing = true)
class SideEffectPollingScheduler(
    private val worker: SideEffectWorker,
) {
    @Scheduled(fixedDelayString = "\${ledger.side-effect.worker.poll-interval:2s}")
    fun run() {
        worker.wake()
    }
}
