package com.kiekk.ledger.api.payment

import com.kiekk.ledger.api.IntegrationTestSupport
import com.kiekk.ledger.testing.runConcurrently
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 완료 기준 7: 상태 전이 (T-1 ~ T-5) */
@SpringBootTest
class PaymentApplierTest : IntegrationTestSupport() {

    @Autowired
    lateinit var repository: PaymentRepository

    @Autowired
    lateinit var applier: PaymentApplier

    private fun payment(status: PaymentStatus = PaymentStatus.REQUESTED): Long {
        val id = repository.insertIfAbsent(
            memberId = 1, idempotencyKey = "key-1", orderId = "order-1",
            pointAmount = 0, cardAmount = 7_000, pgVendor = "A",
        )!!.id
        jdbc.sql("UPDATE payment SET status = :status WHERE id = :id")
            .param("status", status.name).param("id", id).update()
        return id
    }

    private fun find(id: Long) = repository.findById(id)!!

    @ParameterizedTest
    @EnumSource(PaymentStatus::class, names = ["REQUESTED", "UNKNOWN"])
    fun `결과가 정해지지 않은 결제에 승인을 적용하면 APPROVED 가 된다`(from: PaymentStatus) {
        val id = payment(from)

        assertTrue(applier.apply(id, PaymentOutcome.Approved("A-tx-1")))

        assertEquals(PaymentStatus.APPROVED to "A-tx-1", find(id).status to find(id).pgTransactionKey)
    }

    @ParameterizedTest
    @EnumSource(PaymentStatus::class, names = ["REQUESTED", "UNKNOWN"])
    fun `결과가 정해지지 않은 결제에 실패를 적용하면 FAILED 가 된다`(from: PaymentStatus) {
        val id = payment(from)

        assertTrue(applier.apply(id, PaymentOutcome.Failed("LIMIT_EXCEEDED")))

        assertEquals(PaymentStatus.FAILED to "LIMIT_EXCEEDED", find(id).status to find(id).failureReason)
    }

    @Test
    fun `같은 승인을 두 번 적용해도 결과가 같고 두 번째는 아무것도 바꾸지 않는다`() {
        val id = payment()
        applier.apply(id, PaymentOutcome.Approved("A-tx-1"))
        val afterFirst = find(id)

        assertFalse(applier.apply(id, PaymentOutcome.Approved("A-tx-1")))

        assertEquals(afterFirst, find(id))
    }

    @ParameterizedTest
    @EnumSource(PaymentStatus::class, names = ["FAILED", "CANCELED"])
    fun `끝 상태의 결제는 어떤 결과를 적용해도 바뀌지 않는다`(end: PaymentStatus) {
        val id = payment(end)

        assertFalse(applier.apply(id, PaymentOutcome.Approved("A-tx-1")))
        assertFalse(applier.apply(id, PaymentOutcome.Failed("X")))
        assertFalse(applier.apply(id, PaymentOutcome.Unknown))
        assertFalse(applier.apply(id, PaymentOutcome.Canceled("A-tx-1")))

        assertEquals(end, find(id).status)
        assertEquals(null, find(id).pgTransactionKey)
    }

    @ParameterizedTest
    @EnumSource(PaymentStatus::class, names = ["REQUESTED", "UNKNOWN", "APPROVED", "CANCEL_REQUESTED"])
    fun `끝나지 않은 결제에 PG 의 취소를 적용하면 CANCELED 가 된다`(from: PaymentStatus) {
        val id = payment(from)

        assertTrue(applier.apply(id, PaymentOutcome.Canceled("A-tx-1")))
        assertFalse(applier.apply(id, PaymentOutcome.Canceled("A-tx-1")))

        assertEquals(PaymentStatus.CANCELED, find(id).status)
        assertEquals("A-tx-1", find(id).pgTransactionKey)
    }

    @Test
    fun `승인된 결제에 실패나 모름을 적용해도 바뀌지 않는다`() {
        val id = payment()
        applier.apply(id, PaymentOutcome.Approved("A-tx-1"))

        assertFalse(applier.apply(id, PaymentOutcome.Failed("X")))
        assertFalse(applier.apply(id, PaymentOutcome.Unknown))

        assertEquals(PaymentStatus.APPROVED, find(id).status)
        assertEquals(null, find(id).failureReason)
    }

    @Test
    fun `모름은 REQUESTED 인 결제에만 적힌다`() {
        val id = payment()

        assertTrue(applier.apply(id, PaymentOutcome.Unknown))
        assertFalse(applier.apply(id, PaymentOutcome.Unknown))

        assertEquals(PaymentStatus.UNKNOWN, find(id).status)
    }

    /** 응답으로 적용하는 쪽과 복구로 적용하는 쪽이 동시에 오는 경우 */
    @Test
    fun `같은 승인을 동시에 10곳에서 적용해도 한 곳만 적용한다`() {
        val id = payment(PaymentStatus.UNKNOWN)

        val applied = runConcurrently(10) { applier.apply(id, PaymentOutcome.Approved("A-tx-1")) }
            .map { it.getOrThrow() }

        assertEquals(1, applied.count { it })
        assertEquals(PaymentStatus.APPROVED, find(id).status)
    }

    @Test
    fun `승인과 실패가 동시에 와도 먼저 적용된 하나만 남는다`() {
        repeat(10) { round ->
            cleanAll()
            val id = payment(PaymentStatus.UNKNOWN)

            val applied = runConcurrently(2) { index ->
                applier.apply(id, if (index == 0) PaymentOutcome.Approved("A-tx-1") else PaymentOutcome.Failed("X"))
            }.map { it.getOrThrow() }

            assertEquals(1, applied.count { it }, "round=$round")
            val after = find(id)
            // 승인이 이겼으면 실패 사유가 없고, 실패가 이겼으면 거래 키가 없다. 섞이지 않는다.
            if (after.status == PaymentStatus.APPROVED) assertEquals("A-tx-1" to null, after.pgTransactionKey to after.failureReason)
            else assertEquals(null to "X", after.pgTransactionKey to after.failureReason)
        }
    }
}
