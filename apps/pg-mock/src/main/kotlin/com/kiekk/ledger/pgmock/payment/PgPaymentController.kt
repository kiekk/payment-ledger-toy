package com.kiekk.ledger.pgmock.payment

import com.kiekk.ledger.pgmock.config.PgMockProperties
import com.kiekk.ledger.pgmock.fault.FaultPlan
import com.kiekk.ledger.pgmock.fault.ResponseFault
import com.kiekk.ledger.pgmock.settlement.SettlementRow
import com.kiekk.ledger.pgmock.settlement.SettlementService
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.time.LocalDate

data class ApproveRequest(
    val merchantPaymentId: String,
    val merchantOrderId: String,
    val amount: Long,
    val callbackUrl: String? = null,
)

data class TransactionResponse(
    val vendor: String,
    val transactionKey: String,
    val merchantPaymentId: String,
    val merchantOrderId: String,
    val amount: Long,
    val status: PgTransactionStatus,
    val declineReason: String?,
    val approvedAt: Instant?,
    val canceledAt: Instant?,
)

data class TransactionListResponse(val transactions: List<TransactionResponse>)

data class ErrorResponse(val code: String, val message: String)

data class SettlementResponse(val vendor: String, val date: LocalDate, val rows: List<SettlementRow>)

@RestController
@RequestMapping("/pg/v1")
class PgPaymentController(
    private val service: PgPaymentService,
    private val settlementService: SettlementService,
    private val properties: PgMockProperties,
) {

    @PostMapping("/payments")
    fun approve(
        @RequestHeader("Idempotency-Key", required = false) idempotencyKey: String?,
        @RequestBody request: ApproveRequest,
    ): ResponseEntity<Any> {
        if (request.amount <= 0) return error(HttpStatus.BAD_REQUEST, "INVALID_AMOUNT", "금액은 1 이상이어야 한다")

        val outcome = service.approve(
            ApproveCommand(
                idempotencyKey = idempotencyKey,
                merchantPaymentId = request.merchantPaymentId,
                merchantOrderId = request.merchantOrderId,
                amount = request.amount,
                callbackUrl = request.callbackUrl,
            ),
        )
        return respond(outcome.plan) { ResponseEntity.ok(outcome.result!!.toResponse()) }
    }

    @PostMapping("/payments/{transactionKey}/cancel")
    fun cancel(@PathVariable transactionKey: String): ResponseEntity<Any> {
        val outcome = service.cancel(transactionKey)
        return respond(outcome.plan) {
            when (val result = outcome.result!!) {
                is CancelResult.Canceled -> ResponseEntity.ok(result.transaction.toResponse())
                is CancelResult.NotCancelable -> when (result.transaction.status) {
                    PgTransactionStatus.CANCELED ->
                        error(HttpStatus.CONFLICT, "ALREADY_CANCELED", "이미 취소된 거래다")
                    else -> error(HttpStatus.CONFLICT, "NOT_CANCELABLE", "승인된 거래만 취소할 수 있다")
                }
                CancelResult.NotFound -> notFound()
            }
        }
    }

    @GetMapping("/payments/{transactionKey}")
    fun get(@PathVariable transactionKey: String): ResponseEntity<Any> {
        val outcome = service.findByTransactionKey(transactionKey)
        return respond(outcome.plan) { outcome.result?.let { ResponseEntity.ok(it.toResponse()) } ?: notFound() }
    }

    @GetMapping("/payments")
    fun findByMerchantPaymentId(@RequestParam merchantPaymentId: String): ResponseEntity<Any> {
        val outcome = service.findByMerchantPaymentId(merchantPaymentId)
        return respond(outcome.plan) {
            val transactions = outcome.result!!
            if (transactions.isEmpty()) notFound()
            else ResponseEntity.ok(TransactionListResponse(transactions.map { it.toResponse() }))
        }
    }

    /** 그날(UTC) 승인·취소된 건의 목록 */
    @GetMapping("/settlements")
    fun settlements(@RequestParam date: LocalDate): SettlementResponse =
        SettlementResponse(properties.vendor, date, settlementService.daily(date))

    /** 장애 계획대로 기다리고, 실패 응답이면 실패를, 아니면 [success] 를 돌려준다. */
    private fun respond(plan: FaultPlan, success: () -> ResponseEntity<Any>): ResponseEntity<Any> =
        when (plan.responseFault) {
            ResponseFault.TIMEOUT -> {
                sleep(if (plan.responseDelayMs > 0) plan.responseDelayMs else properties.timeoutHold.toMillis())
                error(HttpStatus.GATEWAY_TIMEOUT, "TIMEOUT", "응답 시간 초과")
            }
            ResponseFault.SERVER_ERROR -> {
                sleep(plan.responseDelayMs)
                error(HttpStatus.INTERNAL_SERVER_ERROR, "SERVER_ERROR", "일시적인 오류")
            }
            else -> {
                sleep(plan.responseDelayMs)
                success()
            }
        }

    private fun sleep(millis: Long) {
        if (millis > 0) Thread.sleep(millis)
    }

    private fun notFound(): ResponseEntity<Any> = error(HttpStatus.NOT_FOUND, "NOT_FOUND", "거래가 없다")

    private fun error(status: HttpStatus, code: String, message: String): ResponseEntity<Any> =
        ResponseEntity.status(status).body(ErrorResponse(code, message))

    private fun PgTransaction.toResponse() = TransactionResponse(
        vendor = properties.vendor,
        transactionKey = transactionKey,
        merchantPaymentId = merchantPaymentId,
        merchantOrderId = merchantOrderId,
        amount = amount,
        status = status,
        declineReason = declineReason,
        approvedAt = approvedAt,
        canceledAt = canceledAt,
    )
}
