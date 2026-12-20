package com.kiekk.ledger.api.pg

import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import tools.jackson.databind.JsonNode
import java.time.Duration
import java.time.LocalDate

/**
 * HTTP 로 PG 를 부른다. 판정 원칙: 확실한 것만 확정하고 나머지는 전부 "모름"이다.
 * 타임아웃은 예외 타입이 호출 단계마다 달라서(연결, 헤더, 본문) 타입으로 가르지 않는다.
 */
class HttpPgClient(
    override val vendor: String,
    baseUrl: String,
    connectTimeout: Duration,
    readTimeout: Duration,
) : PgClient {

    private val restClient: RestClient = RestClient.builder()
        .baseUrl(baseUrl)
        .requestFactory(
            SimpleClientHttpRequestFactory().apply {
                setConnectTimeout(connectTimeout)
                setReadTimeout(readTimeout)
            },
        )
        .build()

    override fun approve(paymentId: Long, orderId: String, amount: Long, callbackUrl: String?): PgApproveResult =
        try {
            val body = restClient.post().uri("/pg/v1/payments")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", paymentId.toString())
                .body(
                    mapOf(
                        "merchantPaymentId" to paymentId.toString(),
                        "merchantOrderId" to orderId,
                        "amount" to amount,
                        "callbackUrl" to callbackUrl,
                    ),
                )
                .retrieve()
                .body(JsonNode::class.java)
            when (body?.get("status")?.asString()) {
                "APPROVED" -> PgApproveResult.Approved(body["transactionKey"].asString())
                "DECLINED" -> PgApproveResult.Declined(body["declineReason"]?.asString() ?: "DECLINED")
                else -> PgApproveResult.Unknown("알 수 없는 응답: $body")
            }
        } catch (e: HttpClientErrorException) {
            // 4xx 는 PG 가 요청을 받아 보고 거부한 것이다. 처리되지 않았다고 볼 수 있다.
            PgApproveResult.Declined("PG_REJECTED_${e.statusCode.value()}")
        } catch (e: RestClientException) {
            // 타임아웃, 연결 실패, 5xx, 깨진 응답. 처리됐는지 알 수 없다.
            PgApproveResult.Unknown(e.javaClass.simpleName)
        }

    override fun query(paymentId: Long): PgQueryResult =
        try {
            val body = restClient.get().uri("/pg/v1/payments?merchantPaymentId={id}", paymentId.toString())
                .retrieve()
                .body(JsonNode::class.java)
            val transactions = body?.get("transactions")?.toList().orEmpty()
            fun first(status: String) = transactions.firstOrNull { it["status"].asString() == status }

            // 한 결제에 거래가 여러 건이면 돈이 나간 쪽을 먼저 본다.
            first("APPROVED")?.let { PgQueryResult.Approved(it["transactionKey"].asString()) }
                ?: first("CANCELED")?.let { PgQueryResult.Canceled(it["transactionKey"].asString()) }
                ?: first("DECLINED")?.let { PgQueryResult.Declined(it["declineReason"]?.asString() ?: "DECLINED") }
                ?: PgQueryResult.Unknown("알 수 없는 응답: $body")
        } catch (e: HttpClientErrorException) {
            if (e.statusCode == HttpStatus.NOT_FOUND) PgQueryResult.NotFound
            else PgQueryResult.Unknown("HTTP ${e.statusCode.value()}")
        } catch (e: RestClientException) {
            PgQueryResult.Unknown(e.javaClass.simpleName)
        }

    override fun cancel(transactionKey: String): PgCancelResult =
        try {
            restClient.post().uri("/pg/v1/payments/{key}/cancel", transactionKey).retrieve().toBodilessEntity()
            PgCancelResult.Canceled
        } catch (e: HttpClientErrorException) {
            val code = runCatching { e.getResponseBodyAs(JsonNode::class.java)?.get("code")?.asString() }.getOrNull()
            // 이미 취소된 거래를 다시 취소하면 409 다. 원하는 상태가 이미 됐으므로 성공이다.
            if (code == "ALREADY_CANCELED") PgCancelResult.Canceled
            else PgCancelResult.Rejected("PG_CANCEL_REJECTED_${code ?: e.statusCode.value()}")
        } catch (e: RestClientException) {
            PgCancelResult.Unknown(e.javaClass.simpleName)
        }

    override fun settlement(date: LocalDate): List<PgSettlementRow>? =
        try {
            restClient.get().uri("/pg/v1/settlements?date={date}", date.toString())
                .retrieve().body(JsonNode::class.java)
                ?.get("rows")
                ?.toList()
                ?.map {
                    PgSettlementRow(
                        transactionKey = it["transactionKey"].asString(),
                        merchantPaymentId = it["merchantPaymentId"].asString(),
                        amount = it["amount"].asLong(),
                        type = it["type"].asString(),
                    )
                }
        } catch (e: RestClientException) {
            null
        }

    /** 벤더의 장부에서 승인되고 취소되지 않은 거래. 불변식 V4, V9 검사에만 쓴다 (시험용 API) */
    fun approvedInLedger(): List<PgLedgerApproval> =
        restClient.get().uri("/pg/admin/ledger").retrieve().body(JsonNode::class.java)!!["transactions"].toList()
            .filter { it["status"].asString() == "APPROVED" }
            .map { PgLedgerApproval(vendor, it["transactionKey"].asString(), it["merchantOrderId"].asString(), it["amount"].asLong()) }
}

data class PgLedgerApproval(val vendor: String, val transactionKey: String, val merchantOrderId: String, val amount: Long)
