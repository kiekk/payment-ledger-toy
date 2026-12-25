package com.kiekk.ledger.api.wallet

import com.kiekk.ledger.api.payment.PaymentTestSupport
import com.kiekk.ledger.testing.runConcurrently
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.web.client.RestClient
import kotlin.test.assertEquals

/** X-17: 포인트 차감 방식이 PESSIMISTIC_LOCK 일 때도 송금과 포인트 결제가 같은 지갑에서 겹쳐 잔액이 맞는다 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["ledger.wallet.deduction-strategy=PESSIMISTIC_LOCK"],
)
class WalletTransferWithPessimisticDeductionTest : PaymentTestSupport() {

    private val client: RestClient by lazy { RestClient.create("http://localhost:$port") }

    private fun transfer(from: Long, to: Long, amount: Long, key: String): Int =
        client.post().uri("/api/v1/wallets/transfer")
            .contentType(MediaType.APPLICATION_JSON)
            .header("X-Member-Id", from.toString())
            .header("Idempotency-Key", key)
            .body(mapOf("toMemberId" to to, "amount" to amount))
            .exchange { _, response -> response.statusCode.value() }

    @Test
    fun `같은 지갑에서 송금과 포인트 결제가 동시에 나가도 잔액으로 가능한 만큼만 성공한다`() {
        charge(1_000, memberId = 1)
        charge(1, memberId = 2)

        val statuses = runConcurrently(20) { index ->
            if (index % 2 == 0) "송금 ${transfer(from = 1, to = 2, amount = 100, key = "key-$index")}"
            else "결제 ${pay(orderId = "order-$index", cardAmount = 0, pointAmount = 100).status.value()}"
        }.map { it.getOrThrow() }

        assertEquals(10, statuses.count { it.endsWith(" 200") }, statuses.toString())
        assertEquals(10, statuses.count { it.endsWith(" 422") }, statuses.toString())
        assertEquals(0L to 0L, wallet(1))
        assertInvariantsHold()
    }
}
