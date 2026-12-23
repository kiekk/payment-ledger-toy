package com.kiekk.ledger.pgmock.callback

import com.kiekk.ledger.pgmock.config.PgMockProperties
import com.kiekk.ledger.pgmock.fault.CallbackPlan
import com.kiekk.ledger.pgmock.fault.CallbackRetry
import com.kiekk.ledger.pgmock.fault.MockState
import com.kiekk.ledger.pgmock.payment.PgTransaction
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

enum class CallbackEventType { APPROVED, DECLINED, CANCELED }

data class CallbackEvent(
    val eventId: String,
    val eventType: CallbackEventType,
    val vendor: String,
    val transactionKey: String,
    val merchantPaymentId: String,
    val merchantOrderId: String,
    val amount: Long,
    val occurredAt: Instant,
)

/**
 * 처리 결과를 가맹점의 콜백 URL 로 따로 보낸다.
 * 같은 사건의 중복 전송은 eventId 가 같다. 유실 각본에서는 보내지 않고 기록만 남긴다.
 * 전송이 실패하면 재전송 설정([CallbackRetry])만큼 같은 eventId 로 다시 보낸다.
 */
@Component
class CallbackDispatcher(
    private val jdbc: JdbcClient,
    private val properties: PgMockProperties,
    private val state: MockState,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val scheduler = Executors.newScheduledThreadPool(4)
    private val restClient = RestClient.create()
    private val pending = AtomicInteger()

    /** 보내기로 했지만 아직 끝나지 않은 전송의 수. 재전송이 남은 것도 센다. 테스트가 "콜백이 다 나갔는지" 기다리는 데 쓴다 */
    val pendingCount: Int get() = pending.get()

    fun schedule(transaction: PgTransaction, eventType: CallbackEventType, plan: CallbackPlan) {
        val callbackUrl = transaction.callbackUrl ?: return
        val event = CallbackEvent(
            eventId = UUID.randomUUID().toString(),
            eventType = eventType,
            vendor = properties.vendor,
            transactionKey = transaction.transactionKey,
            merchantPaymentId = transaction.merchantPaymentId,
            merchantOrderId = transaction.merchantOrderId,
            amount = transaction.amount,
            occurredAt = Instant.now(),
        )

        if (plan.drop) {
            record(transaction.id, event, copyNo = 1, attemptNo = 1, delivery = "DROPPED", sent = false)
            return
        }

        val retry = state.callbackRetry

        repeat(plan.copies) { index ->
            // 중복 전송은 조금씩 간격을 둔다.
            val delayMs = plan.delayMs + index * 50L
            pending.incrementAndGet()
            val delivery = Delivery(callbackUrl, transaction.id, event, copyNo = index + 1, retry)
            scheduler.schedule({ attempt(delivery, attemptNo = 1) }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    private data class Delivery(
        val callbackUrl: String,
        val transactionId: Long,
        val event: CallbackEvent,
        val copyNo: Int,
        val retry: CallbackRetry,
    )

    /** 한 번 보낸다. 실패했고 재전송이 남았으면 다음 전송을 예약하고, 아니면 이 전송을 끝낸다 */
    private fun attempt(delivery: Delivery, attemptNo: Int) {
        val delivered = send(delivery.callbackUrl, delivery.transactionId, delivery.event, delivery.copyNo, attemptNo)
        val retriesLeft = attemptNo <= delivery.retry.maxRetries
        val rescheduled = !delivered && retriesLeft && runCatching {
            scheduler.schedule({ attempt(delivery, attemptNo + 1) }, delivery.retry.intervalMs, TimeUnit.MILLISECONDS)
        }.isSuccess
        if (!rescheduled) pending.decrementAndGet()
    }

    private fun send(callbackUrl: String, transactionId: Long, event: CallbackEvent, copyNo: Int, attemptNo: Int): Boolean {
        val delivered = runCatching {
            restClient.post().uri(callbackUrl).body(event).retrieve().toBodilessEntity()
        }.onFailure { log.warn("콜백 전송 실패 eventId={} url={} : {}", event.eventId, callbackUrl, it.toString()) }
            .isSuccess
        runCatching { record(transactionId, event, copyNo, attemptNo, if (delivered) "SENT" else "FAILED", sent = true) }
            .onFailure { log.warn("콜백 기록 실패 eventId={} : {}", event.eventId, it.toString()) }
        return delivered
    }

    private fun record(
        transactionId: Long,
        event: CallbackEvent,
        copyNo: Int,
        attemptNo: Int,
        delivery: String,
        sent: Boolean,
    ) {
        jdbc.sql(
            """
            INSERT INTO pg_callback_log
                (transaction_id, event_id, event_type, copy_no, attempt_no, delivery, scheduled_at, sent_at)
            VALUES (:transactionId, :eventId, :eventType, :copyNo, :attemptNo, :delivery, :scheduledAt,
                    CASE WHEN :sent THEN now() ELSE NULL END)
            """.trimIndent(),
        )
            .param("transactionId", transactionId)
            .param("eventId", event.eventId)
            .param("eventType", event.eventType.name)
            .param("copyNo", copyNo)
            .param("attemptNo", attemptNo)
            .param("delivery", delivery)
            .param("scheduledAt", java.sql.Timestamp.from(event.occurredAt))
            .param("sent", sent)
            .update()
    }

    @PreDestroy
    fun shutdown() {
        scheduler.shutdownNow()
    }
}
