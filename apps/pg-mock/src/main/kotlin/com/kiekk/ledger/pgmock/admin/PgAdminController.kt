package com.kiekk.ledger.pgmock.admin

import com.kiekk.ledger.pgmock.callback.CallbackDispatcher
import com.kiekk.ledger.pgmock.config.PgMockProperties
import com.kiekk.ledger.pgmock.fault.CallbackRetry
import com.kiekk.ledger.pgmock.fault.ChaosConfig
import com.kiekk.ledger.pgmock.fault.MockState
import com.kiekk.ledger.pgmock.fault.OutageWindow
import com.kiekk.ledger.pgmock.fault.ScenarioStep
import com.kiekk.ledger.pgmock.payment.PgTransaction
import com.kiekk.ledger.pgmock.payment.PgTransactionRepository
import com.kiekk.ledger.pgmock.payment.PgTransactionStatus
import com.kiekk.ledger.pgmock.settlement.SettlementTamper
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.http.HttpStatus
import java.time.Duration

data class ScenarioRequest(val steps: List<ScenarioStep>)

data class IdempotencyTtlRequest(val ttlMs: Long?)

data class LedgerResponse(
    val vendor: String,
    /** 승인됐고 취소되지 않은 금액의 합 */
    val approvedAmount: Long,
    val transactions: List<PgTransaction>,
)

/** 장애 주입과 시험용 조회. 실제 PG 에는 없는 API 다. */
@RestController
@RequestMapping("/pg/admin")
class PgAdminController(
    private val state: MockState,
    private val repository: PgTransactionRepository,
    private val properties: PgMockProperties,
    private val callbackDispatcher: CallbackDispatcher,
) {

    /** 보내기로 했지만 아직 끝나지 않은 콜백 전송의 수 */
    @GetMapping("/callbacks/pending")
    fun pendingCallbacks(): Map<String, Int> = mapOf("pending" to callbackDispatcher.pendingCount)

    /** 각본 등록: 이 결제의 몇 번째 호출에 어떤 장애를 낼지 */
    @PutMapping("/scenarios/{merchantPaymentId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun putScenario(@PathVariable merchantPaymentId: String, @RequestBody request: ScenarioRequest) {
        state.putScenario(merchantPaymentId, request.steps)
    }

    /** 확률 모드 설정. 각본이 없는 결제에 적용된다 */
    @PutMapping("/chaos")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun putChaos(@RequestBody config: ChaosConfig) {
        state.chaos = config
    }

    /** 벤더 전체 장애·부분 장애 구간 설정 */
    @PutMapping("/outage")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun putOutage(@RequestBody window: OutageWindow) {
        state.outage = window
    }

    @DeleteMapping("/outage")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun deleteOutage() {
        state.outage = null
    }

    /** 정산 파일에만 넣을 불일치 */
    @PutMapping("/settlement-tamper")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun putSettlementTamper(@RequestBody tamper: SettlementTamper) {
        state.settlementTamper = tamper
    }

    /** 콜백 전송이 실패했을 때 몇 번, 어떤 간격으로 다시 보낼지. 이후에 생기는 콜백부터 적용된다 */
    @PutMapping("/callback-retry")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun putCallbackRetry(@RequestBody retry: CallbackRetry) {
        state.callbackRetry = retry
    }

    /** 멱등 키 유효 시간 바꾸기. ttlMs 가 null 이면 설정 파일의 값으로 돌아간다 */
    @PutMapping("/idempotency-ttl")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun putIdempotencyTtl(@RequestBody request: IdempotencyTtlRequest) {
        state.idempotencyTtlOverride = request.ttlMs?.let(Duration::ofMillis)
    }

    /** 장애 주입 설정을 모두 지운다. 장부는 그대로 둔다 */
    @DeleteMapping("/faults")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun resetFaults() {
        state.reset()
    }

    /** PG 의 내부 장부. 불변식 검사가 결제 서버의 기록과 비교한다 */
    @GetMapping("/ledger")
    fun ledger(): LedgerResponse {
        val transactions = repository.findAll()
        return LedgerResponse(
            vendor = properties.vendor,
            approvedAmount = transactions.filter { it.status == PgTransactionStatus.APPROVED }.sumOf { it.amount },
            transactions = transactions,
        )
    }

    @ExceptionHandler(IllegalArgumentException::class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    fun invalid(e: IllegalArgumentException): Map<String, String?> = mapOf("code" to "INVALID_REQUEST", "message" to e.message)
}
