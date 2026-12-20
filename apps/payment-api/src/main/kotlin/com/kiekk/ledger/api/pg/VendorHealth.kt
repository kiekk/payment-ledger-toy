package com.kiekk.ledger.api.pg

import java.time.Clock
import java.time.Duration
import java.time.Instant

enum class VendorState {
    /** 정상. 가중치대로 받는다 */
    CLOSED,

    /** 차단. 새 결제를 받지 않고, 이 벤더로 가는 조회·취소도 쉰다 */
    OPEN,

    /** 확인 중. 줄인 가중치로 일부만 받아 보고, 실패율이 기준 아래면 단계적으로 되돌린다 */
    HALF_OPEN,
}

data class VendorTransition(val vendor: String, val from: VendorState, val to: VendorState, val reason: String)

/**
 * 벤더별 건강 판정. 상태는 이 객체의 메모리에만 있다. 서버마다 따로 판정하고 서로 공유하지 않는다.
 * 서버끼리 판정이 달라도 괜찮다. 결제마다 맡은 벤더가 기록돼 있고, 그 뒤의 일은 그 벤더로만 가기 때문이다.
 *
 * 차단 조건은 두 겹이다. 시간 창 안의 실패율이나 느린 호출 비율이 기준을 넘고, 그 상태가 [VendorHealthProperties.sustain]
 * 이상 이어져야 한다. 순간적인 실패 몰림으로 벤더를 바꾸지 않기 위해서다.
 */
class VendorHealth(
    vendors: List<String>,
    private val properties: VendorHealthProperties,
    private val clock: Clock,
    private val onTransition: (VendorTransition) -> Unit = {},
) {
    private class Call(val at: Instant, val failed: Boolean, val slow: Boolean)

    private class Gauge {
        var state = VendorState.CLOSED
        val calls = ArrayDeque<Call>()
        var breachingSince: Instant? = null
        var openedAt: Instant? = null
        var step = 0
        var stepCalls = 0
        var stepFailures = 0
        var stepStartedAt: Instant? = null
    }

    private val gauges: Map<String, Gauge> = vendors.associateWith { Gauge() }

    /**
     * PG 호출 한 번의 결과를 반영한다. [failed] 는 타임아웃, 5xx, 연결 실패처럼 답을 받지 못한 호출이다.
     * PG 가 받아 보고 거절한 것(한도 초과, 없는 거래)은 벤더가 살아 있다는 뜻이므로 실패가 아니다.
     */
    fun record(vendor: String, failed: Boolean, elapsed: Duration) {
        update(vendor) { gauge, now, transitions ->
            when (gauge.state) {
                VendorState.CLOSED -> recordClosed(vendor, gauge, now, failed, elapsed >= properties.slowCallThreshold, transitions)
                VendorState.HALF_OPEN -> recordHalfOpen(vendor, gauge, now, failed, transitions)
                // 차단 전에 나간 호출이 이제 끝난 것이다. 판정에 넣지 않는다.
                VendorState.OPEN -> Unit
            }
        }
    }

    fun state(vendor: String): VendorState = update(vendor) { gauge, _, _ -> gauge.state }

    /** 이 벤더로 호출을 보내도 되는가 */
    fun allows(vendor: String): Boolean = state(vendor) != VendorState.OPEN

    /** 설정한 가중치에 곱할 비율. 차단이면 0, 확인 중이면 그 단계의 비율이다 */
    fun weightFactor(vendor: String): Double = update(vendor) { gauge, _, _ ->
        when (gauge.state) {
            VendorState.CLOSED -> 1.0
            VendorState.OPEN -> 0.0
            VendorState.HALF_OPEN -> properties.recoverySteps[gauge.step]
        }
    }

    /** 모든 벤더를 정상으로 되돌린다. 기록은 남기지 않는다. 테스트가 쓴다 */
    fun reset() {
        gauges.values.forEach { gauge ->
            synchronized(gauge) {
                gauge.state = VendorState.CLOSED
                gauge.calls.clear()
                gauge.breachingSince = null
                gauge.openedAt = null
            }
        }
    }

    private fun recordClosed(vendor: String, gauge: Gauge, now: Instant, failed: Boolean, slow: Boolean, transitions: MutableList<VendorTransition>) {
        gauge.calls.addLast(Call(now, failed, slow))
        while (gauge.calls.first().at < now - properties.window) gauge.calls.removeFirst()

        val total = gauge.calls.size
        val failureRate = gauge.calls.count { it.failed }.toDouble() / total
        val slowRate = gauge.calls.count { it.slow }.toDouble() / total
        val breaching = total >= properties.minCalls &&
            (failureRate >= properties.failureRateThreshold || slowRate >= properties.slowCallRateThreshold)
        if (!breaching) {
            gauge.breachingSince = null
            return
        }

        val since = gauge.breachingSince ?: now.also { gauge.breachingSince = it }
        if (Duration.between(since, now) >= properties.sustain) {
            val reason = "실패율 %.2f, 느린 호출 %.2f (호출 %d건)이 %s 이상 이어졌다".format(failureRate, slowRate, total, properties.sustain)
            open(vendor, gauge, now, reason, transitions)
        }
    }

    /**
     * 확인 단계. 호출을 [VendorHealthProperties.recoveryStepCalls] 건씩 묶어 묶음마다 판정한다.
     * 실패 한 건으로 다시 차단하지 않는다. 평소에도 조금씩 실패하는 벤더는 호출이 몰리는 확인 단계를 실패 없이 지날 수 없어서,
     * 그렇게 하면 장애가 끝난 뒤에도 돌아오지 못한다. 차단할 때와 같은 실패율 기준을 쓴다.
     */
    private fun recordHalfOpen(vendor: String, gauge: Gauge, now: Instant, failed: Boolean, transitions: MutableList<VendorTransition>) {
        gauge.stepCalls++
        if (failed) gauge.stepFailures++
        if (gauge.stepCalls < properties.recoveryStepCalls) return

        val failureRate = gauge.stepFailures.toDouble() / gauge.stepCalls
        if (failureRate >= properties.failureRateThreshold) {
            open(vendor, gauge, now, "확인 호출 ${gauge.stepCalls}건의 실패율이 %.2f 다".format(failureRate), transitions)
            return
        }
        // 묶음마다 따로 판정한다. 앞서 쌓인 성공이 뒤에 온 실패를 가리지 않게 한다.
        gauge.stepCalls = 0
        gauge.stepFailures = 0
        // 호출 수만 보면, 이 벤더를 기다리던 조회가 한꺼번에 몰려와 확인 단계를 한순간에 끝낸다.
        if (Duration.between(gauge.stepStartedAt, now) < properties.recoveryStepHold) return

        gauge.step++
        gauge.stepStartedAt = now
        if (gauge.step >= properties.recoverySteps.size) {
            transitions += VendorTransition(vendor, gauge.state, VendorState.CLOSED, "확인 단계를 모두 지났다 (마지막 단계 실패율 %.2f)".format(failureRate))
            gauge.state = VendorState.CLOSED
        }
    }

    private fun open(vendor: String, gauge: Gauge, now: Instant, reason: String, transitions: MutableList<VendorTransition>) {
        transitions += VendorTransition(vendor, gauge.state, VendorState.OPEN, reason)
        gauge.state = VendorState.OPEN
        gauge.openedAt = now
        gauge.calls.clear()
        gauge.breachingSince = null
    }

    private fun <T> update(vendor: String, block: (Gauge, Instant, MutableList<VendorTransition>) -> T): T {
        val gauge = checkNotNull(gauges[vendor]) { "설정에 없는 벤더다: $vendor" }
        val transitions = mutableListOf<VendorTransition>()
        val result = synchronized(gauge) {
            val now = clock.instant()
            // 차단한 지 충분히 지났으면 확인 단계로 넘어간다. 시계가 아니라 다음 호출이 이 전환을 일으킨다.
            if (gauge.state == VendorState.OPEN && now >= gauge.openedAt!! + properties.openFor) {
                transitions += VendorTransition(vendor, VendorState.OPEN, VendorState.HALF_OPEN, "차단 후 ${properties.openFor} 이 지났다")
                gauge.state = VendorState.HALF_OPEN
                gauge.step = 0
                gauge.stepCalls = 0
                gauge.stepFailures = 0
                gauge.stepStartedAt = now
            }
            block(gauge, now, transitions)
        }
        // 기록(DB 쓰기)은 잠금 밖에서 한다.
        transitions.forEach(onTransition)
        return result
    }
}
