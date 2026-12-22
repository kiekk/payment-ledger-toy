package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.callback.CallbackKafkaConsumer.Handled
import com.kiekk.ledger.api.payment.PaymentStatus
import com.kiekk.ledger.api.pg.VendorState
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import java.time.Duration
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 9단계 완료 기준 2~4: 콜백을 Kafka 로 받고, 소비하는 쪽의 판단이 DB 큐와 같다.
 * 리스너는 꺼 두고 처리 함수를 직접 부른다. 리스너를 켠 경로는 [CallbackKafkaFlowTest] 가 본다.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "ledger.callback.transport=KAFKA",
        "ledger.callback.kafka.topic-prefix=handler-test",
        "ledger.callback.kafka.max-attempts=3",
        "spring.kafka.listener.auto-startup=false",
    ],
)
class CallbackKafkaTest : CallbackKafkaTestSupport() {

    @Autowired
    lateinit var consumer: CallbackKafkaConsumer

    private fun position() = "test-${UUID.randomUUID()}"

    /** "처리한 뒤 타임아웃"으로 UNKNOWN 인 결제. PG 는 승인했다 */
    private fun unknownPayment(vararg extraSteps: Map<String, Any>): Long {
        pgScenario(1, step(responseFault = "TIMEOUT", processBeforeFault = true), *extraSteps)
        val paymentId = pay(cardAmount = 7_000).paymentId
        pgMock.awaitCallbacksDelivered()
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))
        return paymentId
    }

    private fun callbackQueries() = attempts().filter { it["caller"] == "CALLBACK" }.map { it["result"] }

    // ---- 완료 기준 2

    @Test
    fun `콜백을 받으면 벤더의 토픽에 넣고 수신함 테이블은 쓰지 않는다`() {
        val body = callbackBody()

        assertEquals(200, postCallback(body).value())

        val record = recordsIn("handler-test.A").single { it.value() == body }
        assertEquals("A-forged", record.key())
        assertEquals(emptyList(), inboxRows())
    }

    @Test
    fun `같은 콜백을 두 번 받으면 토픽에 두 번 들어간다 - 중복은 소비하는 쪽이 견딘다`() {
        val body = callbackBody()

        repeat(2) { assertEquals(200, postCallback(body).value()) }

        assertEquals(2, recordsIn("handler-test.A").count { it.value() == body })
    }

    // ---- 완료 기준 3 (V3, V4, V7)

    @Test
    fun `PG 가 보낸 콜백으로 UNKNOWN 결제를 APPROVED 로 확정한다`() {
        val paymentId = unknownPayment()
        val delivered = recordsIn("handler-test.A").last { it.value().contains("\"merchantPaymentId\":\"$paymentId\"") }

        assertEquals(Handled.Done, consumer.handle("A", delivered.key(), delivered.value(), position()))

        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertInvariantsHold()
    }

    @Test
    fun `같은 콜백을 여러 번 처리해도 결과가 같다`() {
        val paymentId = unknownPayment()
        val body = callbackBody(paymentId = paymentId)

        repeat(3) { assertEquals(Handled.Done, consumer.handle("A", "k", body, position())) }

        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        // 걸러 내지 않으므로 PG 조회는 받은 만큼 나간다.
        assertEquals(listOf<Any?>("APPROVED", "APPROVED", "APPROVED"), callbackQueries())
        assertInvariantsHold()
    }

    @Test
    fun `위조된 승인 콜백은 결제를 바꾸지 못한다 - PG 가 거절한 결제는 그대로 FAILED 다`() {
        pgScenario(1, step(responseFault = "DECLINE_LIMIT"))
        val paymentId = pay().paymentId
        assertEquals(PaymentStatus.FAILED, statusOf(paymentId))

        assertEquals(Handled.Done, consumer.handle("A", "k", callbackBody(paymentId = paymentId, eventType = "APPROVED"), position()))

        assertEquals(PaymentStatus.FAILED, statusOf(paymentId))
        assertInvariantsHold()
    }

    // ---- 완료 기준 4

    @Test
    fun `없는 결제의 콜백은 포기 토픽으로 옮기고 넘어간다`() {
        val body = callbackBody(paymentId = 999)
        val position = position()

        assertEquals(Handled.Done, consumer.handle("A", "k", body, position))

        val dead = deadLetters().single { it.header("source") == position }
        assertEquals(body, dead.value())
        assertEquals("PAYMENT_NOT_FOUND", dead.header("reason"))
    }

    @Test
    fun `PG 조회가 안 되면 간격을 늘려 다시 읽고, 한도를 넘으면 포기 토픽으로 옮긴다`() {
        val paymentId = unknownPayment(*(1..3).map { step(operation = "QUERY", onCall = it, responseFault = "SERVER_ERROR") }.toTypedArray())
        val body = callbackBody(paymentId = paymentId)
        val position = position()

        assertEquals(Handled.RetryAfter(Duration.ofSeconds(2)), consumer.handle("A", "k", body, position))
        assertEquals(Handled.RetryAfter(Duration.ofSeconds(4)), consumer.handle("A", "k", body, position))
        assertTrue(deadLetters().none { it.header("source") == position })
        assertEquals(Handled.Done, consumer.handle("A", "k", body, position))

        assertEquals(1, deadLetters().count { it.header("source") == position })
        // 결제는 건드리지 않았다. 확정은 복구가 한다.
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))
        assertEquals(1, recovery.recoverOnce())
        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertInvariantsHold()
    }

    /** 재처리 도구는 없다. 포기 토픽의 콜백을 운영자가 다시 넣었을 때 소비하는 쪽이 어떻게 되는지만 본다 */
    @Test
    fun `포기 토픽의 콜백을 다시 처리하면 결제를 확정하고, 두 번 처리해도 결과가 같다`() {
        val paymentId = unknownPayment(*(1..3).map { step(operation = "QUERY", onCall = it, responseFault = "SERVER_ERROR") }.toTypedArray())
        val position = position()
        repeat(3) { consumer.handle("A", "k", callbackBody(paymentId = paymentId), position) }
        val dead = deadLetters().single { it.header("source") == position }
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))

        // 다시 넣는 쪽이 넣고 나서 죽어 같은 콜백을 두 번 넣은 경우까지 본다.
        val replays = listOf(position(), position())
        replays.forEach { assertEquals(Handled.Done, consumer.handle("A", dead.key(), dead.value(), it)) }

        assertEquals(PaymentStatus.APPROVED, statusOf(paymentId))
        assertTrue(deadLetters().none { it.header("source") in replays })
        assertInvariantsHold()
    }

    @Test
    fun `콜백을 보낸 벤더가 차단 중이면 시도 횟수를 쓰지 않고 쉰다`() {
        val paymentId = unknownPayment()
        val body = callbackBody(paymentId = paymentId)
        val position = position()
        repeat(4) { vendorHealth.record("A", failed = true, elapsed = Duration.ZERO) }
        clock.advance(Duration.ofSeconds(5))
        vendorHealth.record("A", failed = true, elapsed = Duration.ZERO)
        assertEquals(VendorState.OPEN, vendorHealth.state("A"))

        // 한도(3)보다 많이 읽어도 포기하지 않는다.
        repeat(5) { assertEquals(Handled.RetryAfter(Duration.ofSeconds(2)), consumer.handle("A", "k", body, position)) }

        assertTrue(deadLetters().none { it.header("source") == position })
        assertEquals(emptyList(), callbackQueries())
        assertEquals(PaymentStatus.UNKNOWN, statusOf(paymentId))
    }
}
