package com.kiekk.ledger.api.sideeffect

import com.kiekk.ledger.api.payment.PaymentStatus
import com.kiekk.ledger.api.payment.PaymentTestSupport
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals

/** F-9: 부수효과 워커는 한 묶음보다 많이 밀려 있어도 선점할 행이 없을 때까지 처리한다 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SideEffectWorkerDrainTest : PaymentTestSupport() {

    @Test
    fun `환불 25건이 밀려 있으면 한 번에 모두 처리한다`() {
        val paymentIds = (1..25).map { pay(orderId = "order-$it").paymentId }
        paymentIds.forEach { cancel(it) }
        assertEquals(List(25) { "PENDING" }, sideEffects().map { it["status"] })

        val done = sideEffectWorker.processOnce()

        assertEquals(25, done)
        assertEquals(List(25) { "DONE" }, sideEffects().map { it["status"] })
        paymentIds.forEach { assertEquals(PaymentStatus.CANCELED, statusOf(it)) }
        assertInvariantsHold()
    }
}
