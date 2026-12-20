package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.payment.AttemptCaller
import com.kiekk.ledger.api.payment.PaymentOutcome
import com.kiekk.ledger.api.payment.PaymentRepository
import com.kiekk.ledger.api.payment.PgCallRecorder
import com.kiekk.ledger.api.pg.PgQueryResult
import com.kiekk.ledger.api.pg.VendorHealth
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper

/** 콜백 하나를 보고 내린 판단. 콜백을 어디에 쌓아 두든(DB 큐, Kafka) 같다 */
sealed interface CallbackResolution {
    /** PG 조회로 얻은 현재 상태. 이것을 적용한다 */
    data class Resolved(val paymentId: Long, val outcome: PaymentOutcome) : CallbackResolution

    /** 영구 실패: 다시 해도 결과가 같다 */
    data class Rejected(val reason: String) : CallbackResolution

    /** 일시 실패: PG 조회가 안 됐다 */
    data class Retry(val cause: String) : CallbackResolution

    /** 콜백을 보낸 벤더가 차단 중이다. 조회해도 답이 없으니 시도로 세지 않고 쉰다 */
    data object VendorBlocked : CallbackResolution
}

/**
 * 콜백에 적힌 내용은 적용하지 않는다. 콜백은 "이 결제를 확인해 보라"는 신호로만 쓰고,
 * PG 를 조회해서 얻은 현재 상태를 돌려준다. 그래서 위조된 콜백이 결제를 바꾸지 못하고,
 * 콜백이 중복되거나 순서가 뒤바뀌어도 결과가 같다.
 */
@Component
class CallbackResolver(
    private val payments: PaymentRepository,
    private val pgCalls: PgCallRecorder,
    private val health: VendorHealth,
    private val jsonMapper: JsonMapper,
) {
    /** 트랜잭션 밖에서 부른다. PG 를 호출한다 */
    fun resolve(pgVendor: String, payload: String): CallbackResolution {
        if (!health.allows(pgVendor)) return CallbackResolution.VendorBlocked

        val paymentId = runCatching { jsonMapper.readTree(payload)["merchantPaymentId"].asString().toLong() }
            .getOrElse { return CallbackResolution.Rejected("BAD_PAYLOAD") }
        val payment = payments.findById(paymentId)?.takeIf { it.pgVendor == pgVendor }
            ?: return CallbackResolution.Rejected("PAYMENT_NOT_FOUND")

        val outcome = when (val result = pgCalls.query(payment, AttemptCaller.CALLBACK)) {
            is PgQueryResult.Approved -> PaymentOutcome.Approved(result.transactionKey)
            is PgQueryResult.Declined -> PaymentOutcome.Failed(result.reason)
            is PgQueryResult.Canceled -> PaymentOutcome.Canceled(result.transactionKey)

            // 콜백은 왔는데 PG 에는 그런 결제가 없다. 결제를 건드리지 않는다. 확정은 복구의 기한 규칙이 한다.
            PgQueryResult.NotFound -> return CallbackResolution.Rejected("PG_NO_RECORD")

            is PgQueryResult.Unknown -> return CallbackResolution.Retry(result.cause)
        }
        return CallbackResolution.Resolved(payment.id, outcome)
    }
}
