package com.kiekk.ledger.pgmock.fault

import com.kiekk.ledger.pgmock.settlement.SettlementTamper
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 장애 주입 설정. 전부 메모리에 둔다. 모의 서버를 다시 띄우면 초기화된다.
 * 장부(pg_transaction)만 DB 에 있다.
 */
@Component
class MockState {

    private val scenarios = ConcurrentHashMap<String, List<ScenarioStep>>()
    private val callCounts = ConcurrentHashMap<String, AtomicInteger>()
    private val requestSequence = AtomicLong()

    @Volatile
    var chaos: ChaosConfig = ChaosConfig.OFF

    @Volatile
    var outage: OutageWindow? = null

    @Volatile
    var settlementTamper: SettlementTamper = SettlementTamper.NONE

    @Volatile
    var callbackRetry: CallbackRetry = CallbackRetry.NONE

    /** null 이면 설정 파일의 값을 쓴다 */
    @Volatile
    var idempotencyTtlOverride: Duration? = null

    fun putScenario(merchantPaymentId: String, steps: List<ScenarioStep>) {
        scenarios[merchantPaymentId] = steps
    }

    fun scenarioOf(merchantPaymentId: String): List<ScenarioStep>? = scenarios[merchantPaymentId]

    /** 이 결제의 이 종류 호출이 몇 번째인지 (1부터) */
    fun nextCallCount(merchantPaymentId: String, operation: Operation): Int =
        callCounts.computeIfAbsent("$merchantPaymentId|$operation") { AtomicInteger() }.incrementAndGet()

    fun nextRequestSequence(): Long = requestSequence.incrementAndGet()

    fun reset() {
        scenarios.clear()
        callCounts.clear()
        requestSequence.set(0)
        chaos = ChaosConfig.OFF
        outage = null
        settlementTamper = SettlementTamper.NONE
        callbackRetry = CallbackRetry.NONE
        idempotencyTtlOverride = null
    }
}
