package com.kiekk.ledger.api.wallet

import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

data class ChargeRequest(val amount: Long)

data class TransferRequest(val toMemberId: Long, val amount: Long)

data class TransferResponse(val transferId: Long, val toMemberId: Long, val amount: Long)

data class WalletResponse(val memberId: Long, val balance: Long, val held: Long)

@RestController
@RequestMapping("/api/v1/wallets")
class WalletController(
    private val service: WalletService,
    private val transfers: WalletTransferService,
) {

    @PostMapping("/charge")
    fun charge(
        @RequestHeader("X-Member-Id") memberId: Long,
        @RequestHeader("Idempotency-Key") idempotencyKey: String,
        @RequestBody request: ChargeRequest,
    ): WalletResponse {
        if (request.amount <= 0) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "충전 금액은 1 이상이어야 한다")
        if (idempotencyKey.isBlank() || idempotencyKey.length > 64) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Idempotency-Key 는 1~64자여야 한다")
        }
        return service.charge(memberId, request.amount, idempotencyKey).toResponse()
    }

    @PostMapping("/transfer")
    fun transfer(
        @RequestHeader("X-Member-Id") memberId: Long,
        @RequestHeader("Idempotency-Key") idempotencyKey: String,
        @RequestBody request: TransferRequest,
    ): TransferResponse {
        if (request.amount <= 0) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "송금 금액은 1 이상이어야 한다")
        if (request.toMemberId == memberId) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "자기 자신에게 보낼 수 없다")
        if (idempotencyKey.isBlank() || idempotencyKey.length > 64) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Idempotency-Key 는 1~64자여야 한다")
        }
        return try {
            val transfer = transfers.transfer(memberId, request.toMemberId, request.amount, idempotencyKey)
            TransferResponse(transfer.id, request.toMemberId, transfer.amount)
        } catch (e: WalletNotFoundException) {
            throw ResponseStatusException(HttpStatus.NOT_FOUND, e.message)
        } catch (e: InsufficientBalanceException) {
            throw ResponseStatusException(HttpStatusCode.valueOf(422), e.message)
        } catch (e: TransferKeyReusedException) {
            throw ResponseStatusException(HttpStatusCode.valueOf(422), e.message)
        }
    }

    @GetMapping("/me")
    fun me(@RequestHeader("X-Member-Id") memberId: Long): WalletResponse =
        service.findByMemberId(memberId)?.toResponse()
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "지갑이 없다")

    private fun Wallet.toResponse() = WalletResponse(memberId, balance, held)
}
