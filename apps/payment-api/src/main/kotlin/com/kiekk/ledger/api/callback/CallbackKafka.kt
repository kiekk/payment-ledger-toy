package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.payment.PaymentApplier
import com.kiekk.ledger.api.pg.PgProperties
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.producer.ProducerRecord
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.kafka.core.KafkaAdmin
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.Acknowledgment
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

@ConfigurationProperties("ledger.callback.kafka")
data class CallbackKafkaProperties(
    /** 토픽 이름의 앞부분. 벤더마다 토픽을 따로 둔다: `<prefix>.<벤더>`, 포기한 콜백은 `<prefix>.<벤더>.dlt` */
    val topicPrefix: String = "pg-callbacks",
    val groupId: String = "payment-api-callbacks",
    val partitions: Int = 6,
    /** 브로커가 받았다고 답할 때까지 기다리는 시간. 넘으면 PG 에 5xx 를 준다 */
    val sendTimeout: Duration = Duration.ofSeconds(3),
    /** 이만큼 시도하고도 PG 조회가 안 되면 포기 토픽으로 보낸다 */
    val maxAttempts: Int = 5,
    /** 다시 시도하기까지의 간격. 시도할 때마다 두 배가 된다. 그동안 그 파티션은 멈춘다 */
    val backoffBase: Duration = Duration.ofSeconds(2),
) {
    fun topic(pgVendor: String) = "$topicPrefix.$pgVendor"
    fun deadLetterTopic(pgVendor: String) = "$topicPrefix.$pgVendor.dlt"
    fun vendorOf(topic: String) = topic.removePrefix("$topicPrefix.")
}

/** 토픽 이름을 `@KafkaListener` 에 넘기려고 빈으로 둔다 */
class CallbackTopics(val all: Array<String>)

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("ledger.callback.transport", havingValue = "KAFKA")
class CallbackKafkaConfig {

    @Bean
    fun callbackTopics(kafka: CallbackKafkaProperties, pg: PgProperties) =
        CallbackTopics(pg.vendors.map { kafka.topic(it.name) }.toTypedArray())

    /** 서버가 뜰 때 없는 토픽을 만든다 */
    @Bean
    fun callbackNewTopics(kafka: CallbackKafkaProperties, pg: PgProperties) = KafkaAdmin.NewTopics(
        *pg.vendors.flatMap {
            listOf(NewTopic(kafka.topic(it.name), kafka.partitions, 1), NewTopic(kafka.deadLetterTopic(it.name), 1, 1))
        }.toTypedArray(),
    )
}

/** 콜백을 벤더의 토픽에 넣는다. 브로커가 받았다고 답한 뒤에 돌아온다 */
@Component
@ConditionalOnProperty("ledger.callback.transport", havingValue = "KAFKA")
class KafkaCallbackIntake(
    private val kafka: KafkaTemplate<String, String>,
    private val properties: CallbackKafkaProperties,
) : CallbackIntake {
    override fun accept(pgVendor: String, pgEventId: String, pgTransactionKey: String?, payload: String) {
        // 같은 거래의 콜백은 같은 파티션으로 간다. 중복은 여기서 걸러지지 않는다. 소비하는 쪽이 여러 번 처리해도 결과가 같다.
        kafka.send(properties.topic(pgVendor), pgTransactionKey ?: pgEventId, payload)
            .get(properties.sendTimeout.toMillis(), TimeUnit.MILLISECONDS)
    }
}

/**
 * 토픽의 콜백을 읽어 처리한다. 판단은 DB 큐의 워커와 같은 [CallbackResolver] 가 한다.
 *
 * 오프셋은 처리를 끝낸 뒤에 커밋한다. 처리 중에 죽으면 커밋하지 못한 콜백을 다른 서버가 다시 읽는다(적어도 한 번).
 * 다시 시도할 때는 그 파티션을 멈추고 같은 콜백부터 다시 읽는다. 뒤의 콜백이 앞지르지 않는 대신 함께 기다린다.
 * 벤더마다 토픽이 달라서, 한 벤더가 차단돼도 다른 벤더의 콜백은 기다리지 않는다.
 */
@Component
@ConditionalOnProperty("ledger.callback.transport", havingValue = "KAFKA")
class CallbackKafkaConsumer(
    private val resolver: CallbackResolver,
    private val applier: PaymentApplier,
    private val transaction: TransactionTemplate,
    private val kafka: KafkaTemplate<String, String>,
    private val properties: CallbackKafkaProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 콜백(토픽-파티션-오프셋)마다 시도한 횟수. 메모리에만 있다. 파티션이 다른 서버로 넘어가면 다시 0 부터 센다 */
    private val attempts = ConcurrentHashMap<String, Int>()

    sealed interface Handled {
        /** 끝났다. 오프셋을 넘긴다 */
        data object Done : Handled

        /** 이만큼 쉬고 같은 콜백부터 다시 읽는다 */
        data class RetryAfter(val delay: Duration) : Handled
    }

    @KafkaListener(
        topics = ["#{@callbackTopics.all}"],
        groupId = "\${ledger.callback.kafka.group-id:payment-api-callbacks}",
    )
    fun onMessage(record: ConsumerRecord<String, String>, ack: Acknowledgment) {
        val position = "${record.topic()}-${record.partition()}-${record.offset()}"
        val vendor = properties.vendorOf(record.topic())
        val key = record.key() ?: ""
        val handled = runCatching { handle(vendor, key, record.value(), position) }
            .getOrElse { failure ->
                log.warn("콜백 처리 실패 {} : {}", position, failure.toString())
                // 예상하지 못한 실패도 횟수를 센다. 세지 않으면 고칠 수 없는 콜백 하나가 그 파티션을 영영 막는다.
                // 포기 토픽에 넣는 것마저 실패하면 쉬었다가 다시 읽는다.
                runCatching { retryOrGiveUp(vendor, key, record.value(), position, failure.toString()) }
                    .getOrDefault(Handled.RetryAfter(properties.backoffBase))
            }
        when (handled) {
            Handled.Done -> ack.acknowledge()
            is Handled.RetryAfter -> ack.nack(handled.delay)
        }
    }

    /** 콜백 하나를 처리한다. [position] 은 시도 횟수를 세는 이름이다 */
    fun handle(pgVendor: String, key: String, payload: String, position: String): Handled =
        when (val resolution = resolver.resolve(pgVendor, payload)) {
            is CallbackResolution.Resolved -> {
                transaction.executeWithoutResult { applier.apply(resolution.paymentId, resolution.outcome) }
                attempts.remove(position)
                Handled.Done
            }

            is CallbackResolution.Rejected -> giveUp(pgVendor, key, payload, position, resolution.reason)

            is CallbackResolution.Retry -> retryOrGiveUp(pgVendor, key, payload, position, resolution.cause)

            CallbackResolution.VendorBlocked -> Handled.RetryAfter(properties.backoffBase)
        }

    /** 일시 실패: 간격을 늘려 다시 읽고, 한도를 넘으면 포기한다 */
    private fun retryOrGiveUp(pgVendor: String, key: String, payload: String, position: String, cause: String): Handled {
        val attempt = attempts.merge(position, 1, Int::plus)!!
        return if (attempt >= properties.maxAttempts) {
            giveUp(pgVendor, key, payload, position, cause)
        } else {
            Handled.RetryAfter(properties.backoffBase.multipliedBy(1L shl (attempt - 1)))
        }
    }

    /** 포기 토픽으로 옮긴다. 옮겨진 것을 확인한 뒤에 오프셋을 넘긴다. 결제는 복구가 기한 규칙으로 확정한다 */
    private fun giveUp(pgVendor: String, key: String, payload: String, position: String, reason: String): Handled {
        val record = ProducerRecord(properties.deadLetterTopic(pgVendor), key, payload)
        record.headers().add("reason", reason.take(200).toByteArray())
        record.headers().add("source", position.toByteArray())
        kafka.send(record).get(properties.sendTimeout.toMillis(), TimeUnit.MILLISECONDS)
        attempts.remove(position)
        log.warn("콜백을 포기 토픽으로 보냈다 {} : {}", position, reason)
        return Handled.Done
    }
}
