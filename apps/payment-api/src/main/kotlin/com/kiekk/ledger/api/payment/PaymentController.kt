package com.kiekk.ledger.api.payment

import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

data class PaymentRequest(
    val orderId: String,
    val cardAmount: Long,
    val pointAmount: Long = 0,
)

data class PaymentResponse(
    val paymentId: Long,
    val orderId: String,
    /** PENDING(확인 중), APPROVED, FAILED, CANCELED */
    val status: String,
    val cardAmount: Long,
    val pointAmount: Long,
    val failureReason: String?,
)

@RestController
@RequestMapping("/api/v1/payments")
class PaymentController(
    private val service: PaymentService,
) {

    @PostMapping
    fun request(
        @RequestHeader("X-Member-Id") memberId: Long,
        @RequestHeader("Idempotency-Key") idempotencyKey: String,
        @RequestBody request: PaymentRequest,
    ): ResponseEntity<PaymentResponse> {
        if (idempotencyKey.isBlank() || idempotencyKey.length > 64) badRequest("Idempotency-Key 는 1~64자여야 한다")
        if (request.orderId.isBlank() || request.orderId.length > 64) badRequest("orderId 는 1~64자여야 한다")
        if (request.pointAmount != 0L) badRequest("포인트를 함께 쓰는 결제는 아직 지원하지 않는다")
        if (request.cardAmount <= 0) badRequest("카드 금액은 1 이상이어야 한다")

        val payment = try {
            service.request(PaymentCommand(memberId, idempotencyKey, request.orderId, request.cardAmount))
        } catch (e: OrderAlreadyHasPaymentException) {
            throw ResponseStatusException(HttpStatus.CONFLICT, e.message)
        }
        return payment.toResponseEntity()
    }

    @GetMapping("/{paymentId}")
    fun get(
        @RequestHeader("X-Member-Id") memberId: Long,
        @PathVariable paymentId: Long,
    ): ResponseEntity<PaymentResponse> =
        service.find(memberId, paymentId)?.toResponseEntity()
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "결제가 없다")

    private fun badRequest(message: String): Nothing = throw ResponseStatusException(HttpStatus.BAD_REQUEST, message)

    /** 결과가 정해지지 않은 결제는 202 와 PENDING 으로 보인다. 회원에게 실패라고 말하지 않는다 */
    private fun Payment.toResponseEntity(): ResponseEntity<PaymentResponse> {
        val pending = status in PaymentStatus.UNSETTLED || status == PaymentStatus.CANCEL_REQUESTED
        val body = PaymentResponse(
            paymentId = id,
            orderId = orderId,
            status = if (pending) "PENDING" else status.name,
            cardAmount = cardAmount,
            pointAmount = pointAmount,
            failureReason = failureReason,
        )
        return ResponseEntity.status(if (pending) HttpStatus.ACCEPTED else HttpStatus.OK).body(body)
    }
}
