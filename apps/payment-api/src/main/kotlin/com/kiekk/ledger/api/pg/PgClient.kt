package com.kiekk.ledger.api.pg

import java.time.LocalDate

/**
 * PG 승인 요청의 결과. "모름"을 실패와 다른 타입으로 둔다.
 * 타임아웃이나 5xx 는 PG 가 처리했는지 알 수 없으므로 실패로 다루면 안 된다.
 */
sealed interface PgApproveResult {
    data class Approved(val transactionKey: String) : PgApproveResult
    data class Declined(val reason: String) : PgApproveResult
    data class Unknown(val cause: String) : PgApproveResult
}

sealed interface PgQueryResult {
    data class Approved(val transactionKey: String) : PgQueryResult
    data class Declined(val reason: String) : PgQueryResult
    data class Canceled(val transactionKey: String) : PgQueryResult

    /** PG 가 "그런 결제 없음"이라고 답했다. 조회 자체는 성공했다 */
    data object NotFound : PgQueryResult

    /** 조회가 실패했다. PG 에 기록이 있는지 모른다 */
    data class Unknown(val cause: String) : PgQueryResult
}

sealed interface PgCancelResult {
    /** 이번 호출로 취소됐거나 이미 취소돼 있었다 */
    data object Canceled : PgCancelResult

    /** PG 가 받아 보고 거부했다 (없는 거래, 승인 상태가 아닌 거래) */
    data class Rejected(val reason: String) : PgCancelResult
    data class Unknown(val cause: String) : PgCancelResult
}

/** 정산 파일의 한 줄. [type] 은 APPROVED 또는 CANCELED 다. 하루 안에 승인되고 취소된 거래는 두 줄이다 */
data class PgSettlementRow(
    val transactionKey: String,
    val merchantPaymentId: String,
    val amount: Long,
    val type: String,
)

interface PgClient {
    val vendor: String

    /**
     * [paymentId] 를 PG 의 멱등 키로 보낸다. 같은 결제를 다시 보내도 PG 가 두 번 승인하지 않는다.
     * [callbackUrl] 을 주면 PG 가 처리 결과를 그 주소로도 따로 알려 준다.
     */
    fun approve(paymentId: Long, orderId: String, amount: Long, callbackUrl: String? = null): PgApproveResult

    fun query(paymentId: Long): PgQueryResult

    fun cancel(transactionKey: String): PgCancelResult

    /** [date] (UTC) 에 승인·취소된 건의 목록. 받지 못했으면 null 이다 */
    fun settlement(date: LocalDate): List<PgSettlementRow>?
}
