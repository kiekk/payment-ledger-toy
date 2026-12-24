package com.kiekk.ledger.api.metrics

import com.kiekk.ledger.api.callback.CallbackInboxRepository
import com.kiekk.ledger.api.payment.PaymentStatus
import com.kiekk.ledger.api.queue.ClaimableQueue
import com.kiekk.ledger.api.sideeffect.SideEffectRepository
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.springframework.stereotype.Component
import java.time.Duration

/**
 * 직접 남기는 지표 (Q-4).
 * 카운터와 타이머는 이 서버에서 일어난 것만 센다. 나이는 DB 를 조회하므로 어느 서버에서 읽어도 같다.
 */
@Component
class LedgerMetrics(
    private val registry: MeterRegistry,
    inbox: CallbackInboxRepository,
    sideEffects: SideEffectRepository,
) {
    private val mismatches: Map<String, Counter> = listOf(CALLBACK, SIDE_EFFECT).associateWith { queue ->
        Counter.builder("ledger.queue.claim.token.mismatch")
            .description("선점 토큰 불일치로 완료 표시가 거부되어 롤백한 수")
            .tag("queue", queue)
            .register(registry)
    }

    private val settled: Map<PaymentStatus, Timer> =
        listOf(PaymentStatus.APPROVED, PaymentStatus.FAILED, PaymentStatus.CANCELED).associateWith { result ->
            Timer.builder("ledger.payment.unknown.settle")
                .description("UNKNOWN 이 된 결제가 확정되기까지의 시간")
                .tag("result", result.name)
                .register(registry)
        }

    init {
        oldestAge(CALLBACK, inbox.queue)
        oldestAge(SIDE_EFFECT, sideEffects.queue)
    }

    /** 읽을 때마다 큐 테이블을 한 번 조회한다 */
    private fun oldestAge(queue: String, source: ClaimableQueue) {
        Gauge.builder("ledger.queue.oldest.unfinished.age") { source.oldestUnfinishedAge().toMillis() / 1000.0 }
            .description("끝나지 않은(PENDING, RETRY, PROCESSING) 행 가운데 가장 오래된 것의 나이. 없으면 0")
            .baseUnit("seconds")
            .tag("queue", queue)
            .register(registry)
    }

    fun claimTokenMismatch(queue: String) = mismatches.getValue(queue).increment()

    fun unknownSettled(result: PaymentStatus, elapsed: Duration) = settled.getValue(result).record(elapsed)

    companion object {
        const val CALLBACK = "callback"
        const val SIDE_EFFECT = "side_effect"
    }
}
