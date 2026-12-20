package com.kiekk.ledger.api.callback

import com.kiekk.ledger.testing.KafkaTestcontainer
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.serialization.StringDeserializer
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.time.Duration

/** 9단계: 콜백을 Kafka 로 받는 테스트의 공통 부분. 실제 브로커(Testcontainers)를 쓴다 */
abstract class CallbackKafkaTestSupport : CallbackTestSupport() {

    @Autowired
    lateinit var kafkaProperties: CallbackKafkaProperties

    /** 토픽에 지금까지 쌓인 것 전부. 토픽은 테스트 사이에 비우지 않으므로, 테스트는 자기 콜백을 값으로 골라낸다 */
    fun recordsIn(topic: String): List<ConsumerRecord<String, String>> {
        val config = mapOf<String, Any>("bootstrap.servers" to KafkaTestcontainer.bootstrapServers)
        KafkaConsumer(config, StringDeserializer(), StringDeserializer()).use { consumer ->
            val partitions = consumer.partitionsFor(topic).map { TopicPartition(it.topic(), it.partition()) }
            consumer.assign(partitions)
            consumer.seekToBeginning(partitions)
            val ends = consumer.endOffsets(partitions)
            val records = mutableListOf<ConsumerRecord<String, String>>()
            while (partitions.any { consumer.position(it) < ends.getValue(it) }) {
                records += consumer.poll(Duration.ofMillis(200))
            }
            return records
        }
    }

    fun deadLetters(vendor: String = "A") = recordsIn(kafkaProperties.deadLetterTopic(vendor))

    fun ConsumerRecord<String, String>.header(name: String): String? = headers().lastHeader(name)?.value()?.let { String(it) }

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun kafkaProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.kafka.bootstrap-servers") { KafkaTestcontainer.bootstrapServers }
        }
    }
}
