package com.kiekk.ledger.testing

import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.net.ServerSocket

const val KAFKA_IMAGE = "apache/kafka:3.9.0"

/**
 * 테스트 JVM 하나가 같이 쓰는 Kafka 브로커 1대(KRaft). 처음 쓸 때 뜬다.
 * 브로커는 자기 주소를 클라이언트에게 알려 줘야 해서, 뜨기 전에 호스트의 빈 포트를 정해 같은 번호로 연다.
 */
object KafkaTestcontainer {
    private val started: Pair<GenericContainer<*>, Int> by lazy {
        // 고른 포트를 그사이 다른 프로세스가 가져갔을 수 있다. 포트를 새로 골라 몇 번 더 해 본다.
        var failure: Throwable? = null
        repeat(3) {
            val port = ServerSocket(0).use { it.localPort }
            runCatching { return@lazy start(port) to port }.onFailure { failure = it }
        }
        throw IllegalStateException("Kafka 컨테이너를 띄우지 못했다", failure)
    }

    private fun start(port: Int): GenericContainer<*> =
        GenericContainer(DockerImageName.parse(KAFKA_IMAGE)).apply {
            portBindings = listOf("$port:$port")
            withExposedPorts(port)
            withEnv(
                mapOf(
                    "KAFKA_NODE_ID" to "1",
                    "KAFKA_PROCESS_ROLES" to "broker,controller",
                    "KAFKA_LISTENERS" to "PLAINTEXT://:$port,CONTROLLER://:9093",
                    "KAFKA_ADVERTISED_LISTENERS" to "PLAINTEXT://localhost:$port",
                    "KAFKA_CONTROLLER_LISTENER_NAMES" to "CONTROLLER",
                    "KAFKA_LISTENER_SECURITY_PROTOCOL_MAP" to "CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT",
                    "KAFKA_CONTROLLER_QUORUM_VOTERS" to "1@localhost:9093",
                    "KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR" to "1",
                    "KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR" to "1",
                    "KAFKA_TRANSACTION_STATE_LOG_MIN_ISR" to "1",
                    "KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS" to "0",
                ),
            )
            waitingFor(Wait.forLogMessage(".*Kafka Server started.*", 1))
            start()
        }

    val bootstrapServers: String get() = "localhost:${started.second}"
}
