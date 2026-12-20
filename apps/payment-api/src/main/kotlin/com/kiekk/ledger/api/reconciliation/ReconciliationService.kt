package com.kiekk.ledger.api.reconciliation

import com.kiekk.ledger.api.payment.AttemptCaller
import com.kiekk.ledger.api.payment.Payment
import com.kiekk.ledger.api.payment.PaymentApplier
import com.kiekk.ledger.api.payment.PaymentOutcome
import com.kiekk.ledger.api.payment.PaymentRepository
import com.kiekk.ledger.api.payment.PaymentStatus
import com.kiekk.ledger.api.payment.PgCallRecorder
import com.kiekk.ledger.api.pg.PgClients
import com.kiekk.ledger.api.pg.PgQueryResult
import com.kiekk.ledger.api.pg.PgSettlementRow
import com.kiekk.ledger.api.pg.VendorHealth
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneOffset

@ConfigurationProperties("ledger.reconciliation")
data class ReconciliationProperties(
    val enabled: Boolean = true,
    /** 매일 이 시각(UTC)에 전날 치를 돈다 */
    val cron: String = "0 10 0 * * *",
    /** 잠금이 유효한 시간. 대사 한 번보다 충분히 길어야 한다 */
    val lockFor: Duration = Duration.ofMinutes(10),
)

sealed interface ReconciliationResult {
    data class Completed(val runId: Long) : ReconciliationResult

    /** 다른 서버가 돌고 있어서 이번에는 돌지 않았다 */
    data object Skipped : ReconciliationResult

    /** 벤더가 차단 중이라 돌지 않았다. 정산 파일도 조회도 받을 수 없다 */
    data object VendorBlocked : ReconciliationResult
}

/** 정산 파일을 받지 못했다. 비교한 것이 없다 */
class SettlementUnavailableException : RuntimeException("PG 정산 파일을 받지 못했다")

/**
 * PG 의 일별 정산 파일과 내부 결제를 비교한다. 응답, 콜백, 복구가 모두 놓친 차이를 찾는 마지막 그물이다.
 *
 * 고치는 범위는 "상태 차이를 PG 기준으로 맞추는 것"까지다. 그것도 정산 파일을 그대로 믿지 않고 PG 를 조회한 결과를
 * 적용 함수로 넘긴다. 대사만의 쓰기 경로는 없다. 금액이 다르거나 한쪽에만 있는 건은 사람이 보게 남긴다.
 */
@Service
class ReconciliationService(
    private val jobLock: JobLock,
    private val repository: ReconciliationRepository,
    private val payments: PaymentRepository,
    private val pgClients: PgClients,
    private val health: VendorHealth,
    private val pgCalls: PgCallRecorder,
    private val applier: PaymentApplier,
    private val properties: ReconciliationProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 대사는 벤더마다 따로 돈다. 잠금도 벤더마다 따로다 */
    fun run(vendor: String, targetDate: LocalDate): ReconciliationResult {
        val pgClient = pgClients.get(vendor)
        if (!health.allows(vendor)) return ReconciliationResult.VendorBlocked
        val token = jobLock.tryAcquire(lockName(vendor), properties.lockFor) ?: return ReconciliationResult.Skipped
        try {
            val rows = pgClient.settlement(targetDate) ?: throw SettlementUnavailableException()
            val runId = repository.start(vendor, targetDate)
            val comparedCount = compare(runId, vendor, targetDate, rows)
            repository.finish(runId, comparedCount)

            val needsReview = repository.findDiffs(runId).count { it.handling == DiffHandling.NEEDS_REVIEW }
            // 알림이 붙을 자리다. 지금은 로그만 남긴다.
            if (needsReview > 0) log.error("대사 결과 사람이 볼 건이 있다 vendor={} date={} runId={} count={}", vendor, targetDate, runId, needsReview)
            return ReconciliationResult.Completed(runId)
        } finally {
            jobLock.release(lockName(vendor), token)
        }
    }

    /** 비교한 결제 수를 돌려준다 */
    private fun compare(runId: Long, vendor: String, targetDate: LocalDate, rows: List<PgSettlementRow>): Int {
        val byPayment = rows.groupBy { it.merchantPaymentId }
        byPayment.values.forEach { compareOne(vendor, it)?.let { diff -> repository.insertDiffIfAbsent(runId, diff) } }

        // 내부에서는 승인인데 정산 파일에 없는 결제
        val onlyInternal = payments.findCardApprovedOn(vendor, targetDate)
            .filterNot { it.id.toString() in byPayment.keys }
        onlyInternal.forEach {
            repository.insertDiffIfAbsent(
                runId,
                ReconciliationDiff(
                    DiffKind.ONLY_INTERNAL, it.id, it.pgTransactionKey,
                    internalValue = "${it.status} ${it.cardAmount}", pgValue = null,
                    handling = DiffHandling.NEEDS_REVIEW, note = "정산 파일에 없다",
                ),
            )
        }
        return byPayment.size + onlyInternal.size
    }

    /** 정산 파일의 한 결제(승인 줄, 있으면 취소 줄)를 내부 결제와 비교한다. 차이가 없으면 null 이다 */
    private fun compareOne(vendor: String, rows: List<PgSettlementRow>): ReconciliationDiff? {
        val transactionKey = rows.first().transactionKey
        val pgAmount = rows.first().amount
        val pgCanceled = rows.any { it.type == "CANCELED" }
        val pgValue = "${if (pgCanceled) "CANCELED" else "APPROVED"} $pgAmount"

        val payment = rows.first().merchantPaymentId.toLongOrNull()
            ?.let(payments::findById)
            ?.takeIf { it.pgVendor == vendor }
            ?: return ReconciliationDiff(
                DiffKind.ONLY_IN_PG, null, transactionKey, internalValue = null, pgValue = pgValue,
                handling = DiffHandling.NEEDS_REVIEW, note = "내부에 없는 결제다",
            )

        fun diff(kind: DiffKind, handling: DiffHandling, note: String) = ReconciliationDiff(
            kind, payment.id, transactionKey, internalValue = "${payment.status} ${payment.cardAmount}", pgValue = pgValue,
            handling = handling, note = note,
        )

        // 금액이 다르면 상태도 맞추지 않는다. 무엇이 맞는지 사람이 정해야 한다.
        if (pgAmount != payment.cardAmount) return diff(DiffKind.AMOUNT_MISMATCH, DiffHandling.NEEDS_REVIEW, "금액이 다르다")
        if (agrees(payment.status, pgCanceled)) return null

        // 상태가 다르다. 정산 파일은 "이 결제를 확인해 보라"는 신호로만 쓰고, PG 를 조회한 결과를 적용한다.
        val outcome = when (val state = pgCalls.query(payment, AttemptCaller.RECONCILIATION)) {
            is PgQueryResult.Approved -> PaymentOutcome.Approved(state.transactionKey)
            is PgQueryResult.Canceled -> PaymentOutcome.Canceled(state.transactionKey)
            else -> return diff(DiffKind.STATUS_MISMATCH, DiffHandling.NEEDS_REVIEW, "PG 조회 결과가 정산 파일과 다르다: ${state.javaClass.simpleName}")
        }
        applier.apply(payment.id, outcome)

        val after = checkNotNull(payments.findById(payment.id)).status
        return when {
            agrees(after, outcome is PaymentOutcome.Canceled) -> diff(DiffKind.STATUS_MISMATCH, DiffHandling.AUTO_FIXED, "$after 로 맞췄다")
            // 실패로 확정한 결제에 승인이 남아 있었다. 적용 함수가 결제는 두고 PG 취소를 기록했다.
            after == PaymentStatus.FAILED -> diff(DiffKind.STATUS_MISMATCH, DiffHandling.AUTO_FIXED, "결제는 FAILED 로 두고 PG 취소를 기록했다")
            else -> diff(DiffKind.STATUS_MISMATCH, DiffHandling.NEEDS_REVIEW, "자동으로 맞출 수 없는 상태다")
        }
    }

    /** 내부 상태가 PG 의 상태와 어긋나지 않는가 */
    private fun agrees(status: PaymentStatus, pgCanceled: Boolean): Boolean =
        if (pgCanceled) status == PaymentStatus.CANCELED || status == PaymentStatus.FAILED
        // 환불이 진행 중인 결제는 PG 에 아직 승인으로 남아 있는 것이 정상이다.
        else status == PaymentStatus.APPROVED || status == PaymentStatus.CANCEL_REQUESTED

    fun find(runId: Long): Pair<ReconciliationRun, List<ReconciliationDiff>>? =
        repository.findRun(runId)?.let { it to repository.findDiffs(runId) }

    companion object {
        fun lockName(vendor: String) = "reconciliation:$vendor"
    }
}

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty("ledger.reconciliation.enabled", havingValue = "true", matchIfMissing = true)
class ReconciliationScheduler(
    private val service: ReconciliationService,
    private val pgClients: PgClients,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(cron = "\${ledger.reconciliation.cron:0 10 0 * * *}", zone = "UTC")
    fun run() {
        val yesterday = LocalDate.now(ZoneOffset.UTC).minusDays(1)
        pgClients.vendors.forEach { vendor ->
            runCatching { service.run(vendor, yesterday) }
                .onSuccess { if (it !is ReconciliationResult.Completed) log.warn("대사를 건너뛰었다 vendor={} : {}", vendor, it) }
                .onFailure { log.error("대사 실패 vendor={} : {}", vendor, it.toString()) }
        }
    }
}
