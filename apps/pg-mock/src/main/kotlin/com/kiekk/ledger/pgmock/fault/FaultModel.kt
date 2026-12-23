package com.kiekk.ledger.pgmock.fault

import java.time.Instant

enum class Operation { APPROVE, CANCEL, QUERY }

enum class ResponseFault {
    /** 정상 응답 */
    NONE,

    /** 명확한 거절: 한도 초과 (승인에만 해당) */
    DECLINE_LIMIT,

    /** 명확한 거절: 잘못된 카드 (승인에만 해당) */
    DECLINE_INVALID_CARD,

    /** 응답을 붙잡아 두었다가 504. 호출하는 쪽은 타임아웃을 본다 */
    TIMEOUT,

    /** 즉시 500 */
    SERVER_ERROR,
}

data class CallbackPlan(
    /** 같은 콜백을 몇 번 보낼지 */
    val copies: Int = 1,
    /** 몇 ms 뒤에 보낼지 */
    val delayMs: Long = 0,
    /** true 면 보내지 않는다 (유실) */
    val drop: Boolean = false,
) {
    init {
        require(copies >= 1) { "copies 는 1 이상이어야 한다" }
        require(delayMs >= 0) { "delayMs 는 0 이상이어야 한다" }
    }
}

/**
 * 콜백 재전송. 전송이 실패하면(연결 실패, 2xx 가 아닌 응답) [intervalMs] 간격으로 [maxRetries] 번까지 다시 보낸다.
 * 다시 보내는 콜백의 eventId 는 처음과 같다. 기본값은 재전송 없음이다.
 */
data class CallbackRetry(
    val maxRetries: Int = 0,
    val intervalMs: Long = 1_000,
) {
    init {
        require(maxRetries >= 0) { "maxRetries 는 0 이상이어야 한다" }
        require(intervalMs >= 0) { "intervalMs 는 0 이상이어야 한다" }
    }

    companion object {
        val NONE = CallbackRetry()
    }
}

data class FaultPlan(
    val responseFault: ResponseFault = ResponseFault.NONE,
    /**
     * TIMEOUT, SERVER_ERROR 일 때만 뜻이 있다.
     * true 면 요청을 실제로 처리한 뒤 실패 응답을 낸다 ("처리됐는데 응답만 못 받음").
     */
    val processBeforeFault: Boolean = false,
    /** 응답 전에 기다리는 시간. TIMEOUT 에서 0 이면 설정의 timeout-hold 를 쓴다 */
    val responseDelayMs: Long = 0,
    val callback: CallbackPlan = CallbackPlan(),
) {
    val failsResponse: Boolean
        get() = responseFault == ResponseFault.TIMEOUT || responseFault == ResponseFault.SERVER_ERROR

    companion object {
        val NORMAL = FaultPlan()
    }
}

/** 각본의 한 단계: [operation] 의 [onCall] 번째 호출에 [plan] 을 적용한다. */
data class ScenarioStep(
    val operation: Operation,
    val onCall: Int = 1,
    val plan: FaultPlan,
) {
    init {
        require(onCall >= 1) { "onCall 은 1 이상이어야 한다" }
    }
}

enum class ChaosFault {
    DECLINE_LIMIT,
    DECLINE_INVALID_CARD,
    TIMEOUT_NOT_PROCESSED,
    TIMEOUT_PROCESSED,
    SERVER_ERROR,
    SLOW,
    CALLBACK_DUPLICATE,
    CALLBACK_DROP,
    CALLBACK_DELAY,
}

/**
 * 확률 모드 설정. 응답 장애(DECLINE_*, TIMEOUT_*, SERVER_ERROR, SLOW)는 서로 배타적이고 합이 1 이하여야 한다.
 * 콜백 장애(CALLBACK_*)는 응답 장애와 독립이다.
 */
data class ChaosConfig(
    val seed: Long = 0,
    val probabilities: Map<ChaosFault, Double> = emptyMap(),
    val slowDelayMs: Long = 2_000,
    val callbackDelayMs: Long = 3_000,
) {
    init {
        require(probabilities.values.all { it in 0.0..1.0 }) { "확률은 0 이상 1 이하여야 한다" }
        require(RESPONSE_FAULTS.sumOf { probabilities[it] ?: 0.0 } <= 1.0 + 1e-9) { "응답 장애 확률의 합이 1 을 넘는다" }
    }

    companion object {
        val RESPONSE_FAULTS = listOf(
            ChaosFault.DECLINE_LIMIT,
            ChaosFault.DECLINE_INVALID_CARD,
            ChaosFault.TIMEOUT_NOT_PROCESSED,
            ChaosFault.TIMEOUT_PROCESSED,
            ChaosFault.SERVER_ERROR,
            ChaosFault.SLOW,
        )
        val OFF = ChaosConfig()
    }
}

/**
 * 벤더 장애 구간. [affectedRatio] 가 1.0 이면 전체 장애, 그보다 작으면 부분 장애다.
 * 구간 안에서 걸린 요청은 처리되지 않는다.
 */
data class OutageWindow(
    val startsAt: Instant,
    val endsAt: Instant,
    val affectedRatio: Double = 1.0,
    /** TIMEOUT, SERVER_ERROR 또는 NONE(느려지기만 함) */
    val fault: ResponseFault = ResponseFault.SERVER_ERROR,
    val extraDelayMs: Long = 0,
) {
    init {
        require(endsAt.isAfter(startsAt)) { "endsAt 은 startsAt 뒤여야 한다" }
        require(affectedRatio in 0.0..1.0) { "affectedRatio 는 0 이상 1 이하여야 한다" }
        require(fault in setOf(ResponseFault.NONE, ResponseFault.TIMEOUT, ResponseFault.SERVER_ERROR)) {
            "장애 구간의 fault 는 NONE, TIMEOUT, SERVER_ERROR 중 하나여야 한다"
        }
    }

    fun covers(now: Instant): Boolean = !now.isBefore(startsAt) && now.isBefore(endsAt)
}
