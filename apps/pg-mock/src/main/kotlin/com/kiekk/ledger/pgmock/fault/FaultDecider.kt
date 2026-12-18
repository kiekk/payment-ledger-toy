package com.kiekk.ledger.pgmock.fault

import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Instant
import java.util.SplittableRandom

/**
 * 요청 하나에 어떤 장애를 낼지 정한다.
 * 우선순위: 벤더 장애 구간 > 각본 > 확률 설정 > 정상.
 */
@Component
class FaultDecider(
    private val state: MockState,
    private val clock: Clock = Clock.systemUTC(),
) {

    fun decide(merchantPaymentId: String, operation: Operation): FaultPlan {
        val callCount = state.nextCallCount(merchantPaymentId, operation)

        outagePlan(clock.instant())?.let { return it }

        state.scenarioOf(merchantPaymentId)?.let { steps ->
            return steps.firstOrNull { it.operation == operation && it.onCall == callCount }?.plan
                ?: FaultPlan.NORMAL
        }

        return chaosPlan(state.chaos, merchantPaymentId, operation, callCount)
    }

    private fun outagePlan(now: Instant): FaultPlan? {
        val outage = state.outage ?: return null
        if (!outage.covers(now)) return null

        // 요청 순번으로 난수를 만들어, 같은 순서의 요청은 같은 결과를 받게 한다.
        val random = SplittableRandom(mix(state.chaos.seed, "outage", state.nextRequestSequence()))
        if (random.nextDouble() >= outage.affectedRatio) return null

        return FaultPlan(
            responseFault = outage.fault,
            processBeforeFault = false,
            responseDelayMs = outage.extraDelayMs,
            callback = CallbackPlan(),
        )
    }

    companion object {

        /**
         * 확률 모드. 시드, 결제 ID, 호출 종류, 호출 순번이 같으면 항상 같은 결과를 낸다.
         * 요청이 들어온 순서와 무관하다.
         */
        fun chaosPlan(chaos: ChaosConfig, merchantPaymentId: String, operation: Operation, callCount: Int): FaultPlan {
            if (chaos.probabilities.isEmpty()) return FaultPlan.NORMAL

            val random = SplittableRandom(mix(chaos.seed, "$merchantPaymentId|$operation", callCount.toLong()))
            val responseDraw = random.nextDouble()
            val duplicateDraw = random.nextDouble()
            val dropDraw = random.nextDouble()
            val delayDraw = random.nextDouble()

            var response = pickResponseFault(chaos, responseDraw)
            // 거절은 승인에만 있다.
            if (operation != Operation.APPROVE &&
                (response == ChaosFault.DECLINE_LIMIT || response == ChaosFault.DECLINE_INVALID_CARD)
            ) {
                response = null
            }

            val callback = CallbackPlan(
                copies = if (duplicateDraw < chaos.p(ChaosFault.CALLBACK_DUPLICATE)) 2 else 1,
                delayMs = if (delayDraw < chaos.p(ChaosFault.CALLBACK_DELAY)) chaos.callbackDelayMs else 0,
                drop = dropDraw < chaos.p(ChaosFault.CALLBACK_DROP),
            )

            return when (response) {
                null -> FaultPlan(callback = callback)
                ChaosFault.DECLINE_LIMIT -> FaultPlan(ResponseFault.DECLINE_LIMIT, callback = callback)
                ChaosFault.DECLINE_INVALID_CARD -> FaultPlan(ResponseFault.DECLINE_INVALID_CARD, callback = callback)
                ChaosFault.TIMEOUT_NOT_PROCESSED -> FaultPlan(ResponseFault.TIMEOUT, processBeforeFault = false)
                ChaosFault.TIMEOUT_PROCESSED ->
                    FaultPlan(ResponseFault.TIMEOUT, processBeforeFault = true, callback = callback)
                ChaosFault.SERVER_ERROR -> FaultPlan(ResponseFault.SERVER_ERROR, processBeforeFault = false)
                ChaosFault.SLOW -> FaultPlan(responseDelayMs = chaos.slowDelayMs, callback = callback)
                else -> error("응답 장애가 아니다: $response")
            }
        }

        private fun pickResponseFault(chaos: ChaosConfig, draw: Double): ChaosFault? {
            var cumulative = 0.0
            for (fault in ChaosConfig.RESPONSE_FAULTS) {
                cumulative += chaos.p(fault)
                if (draw < cumulative) return fault
            }
            return null
        }

        private fun ChaosConfig.p(fault: ChaosFault): Double = probabilities[fault] ?: 0.0

        private fun mix(seed: Long, key: String, n: Long): Long {
            var h = seed xor -0x61c8864680b583ebL
            h = h * 31 + key.hashCode()
            h = h * 31 + n
            return h
        }
    }
}
