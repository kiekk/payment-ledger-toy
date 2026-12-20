package com.kiekk.ledger.api.payment

import com.kiekk.ledger.api.ServerInstance
import com.kiekk.ledger.api.pg.PgQueryResult
import com.kiekk.ledger.api.pg.VendorHealth
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Duration

@ConfigurationProperties("ledger.recovery")
data class RecoveryProperties(
    val enabled: Boolean = true,
    val interval: Duration = Duration.ofSeconds(5),
    val requestedGrace: Duration = Duration.ofSeconds(10),
    val giveUpAfter: Duration = Duration.ofSeconds(60),
    val batchSize: Int = 100,
)

/**
 * 결과가 정해지지 않은 결제를 PG 조회로 확정한다.
 * 잠금이나 선점 없이 돈다. 여러 서버에서 같은 결제를 동시에 조회해도 적용은 조건부 전이라서 한 번만 된다.
 */
@Component
class PaymentRecovery(
    private val repository: PaymentRepository,
    private val pgCalls: PgCallRecorder,
    private val applier: PaymentApplier,
    private val health: VendorHealth,
    private val properties: RecoveryProperties,
    private val server: ServerInstance,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 확정한 결제 수를 돌려준다 */
    fun recoverOnce(): Int =
        repository.findRecoveryTargets(properties.requestedGrace, properties.batchSize)
            // 결제를 맡은 벤더가 차단 중이면 쉰다. 다른 벤더에 물어봐도 답이 없고, 다른 벤더로 다시 보내면 이중 승인이 난다.
            .filter { health.allows(it.payment.pgVendor) }
            .count { target ->
                // 종료가 시작됐으면 남은 결제는 다음 주기나 다른 서버에 맡긴다.
                if (server.stopping) return@count false
            runCatching { recover(target) }
                .onFailure { log.warn("결제 복구 실패 paymentId={} : {}", target.payment.id, it.toString()) }
                .getOrDefault(false)
        }

    private fun recover(target: RecoveryTarget): Boolean {
        val payment = target.payment
        return when (val result = pgCalls.query(payment, AttemptCaller.RECOVERY)) {
            is PgQueryResult.Approved -> applier.apply(payment.id, PaymentOutcome.Approved(result.transactionKey))
            is PgQueryResult.Declined -> applier.apply(payment.id, PaymentOutcome.Failed(result.reason))

            // PG 가 "기록 없음"이라고 답했다. 요청이 아직 가는 중일 수 있으므로 기한이 지난 뒤에만 실패로 확정한다.
            PgQueryResult.NotFound ->
                if (target.age >= properties.giveUpAfter) applier.apply(payment.id, PaymentOutcome.Failed(NO_PG_RECORD))
                else false

            // 조회가 실패했으면 아무것도 확정하지 않는다. 다음 주기에 다시 본다.
            is PgQueryResult.Unknown -> false

            is PgQueryResult.Canceled -> applier.apply(payment.id, PaymentOutcome.Canceled(result.transactionKey))
        }
    }

    companion object {
        const val NO_PG_RECORD = "PG_NO_RECORD"
    }
}

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty("ledger.recovery.enabled", havingValue = "true", matchIfMissing = true)
class PaymentRecoveryScheduler(
    private val recovery: PaymentRecovery,
) {
    @Scheduled(fixedDelayString = "\${ledger.recovery.interval:5s}")
    fun run() {
        recovery.recoverOnce()
    }
}
