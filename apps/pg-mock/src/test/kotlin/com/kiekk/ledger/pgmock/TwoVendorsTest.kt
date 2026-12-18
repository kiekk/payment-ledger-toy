package com.kiekk.ledger.pgmock

import com.kiekk.ledger.testing.POSTGRES_IMAGE
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.http.MediaType
import org.springframework.web.client.RestClient
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import tools.jackson.databind.JsonNode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 완료 기준 7: 벤더 이름·포트·DB 를 설정으로 바꿔 두 개를 동시에 띄운다 (M-10) */
class TwoVendorsTest {

    @Test
    fun `벤더 A 와 B 를 동시에 띄우면 장부와 거래 키가 따로다`() {
        PostgreSQLContainer(DockerImageName.parse(POSTGRES_IMAGE)).use { postgres ->
            postgres.start()
            postgres.createConnection("").use { connection ->
                connection.createStatement().use {
                    it.execute("CREATE DATABASE pgmock_a")
                    it.execute("CREATE DATABASE pgmock_b")
                }
            }

            val vendorA = startVendor(postgres, vendor = "A", database = "pgmock_a")
            val vendorB = startVendor(postgres, vendor = "B", database = "pgmock_b")
            try {
                val a = clientOf(vendorA)
                val b = clientOf(vendorB)

                val approvedByA = approve(a, "pay-1", 1_000)
                approve(b, "pay-2", 2_000)
                approve(b, "pay-3", 3_000)

                assertEquals("A", approvedByA["vendor"].asString())
                assertTrue(approvedByA["transactionKey"].asString().startsWith("A-"))
                val ledgerA = a.get().uri("/pg/admin/ledger").retrieve().body(JsonNode::class.java)!!
                val ledgerB = b.get().uri("/pg/admin/ledger").retrieve().body(JsonNode::class.java)!!
                assertEquals("A" to 1_000L, ledgerA["vendor"].asString() to ledgerA["approvedAmount"].asLong())
                assertEquals("B" to 5_000L, ledgerB["vendor"].asString() to ledgerB["approvedAmount"].asLong())
                assertTrue(ledgerB["transactions"].all { it["transactionKey"].asString().startsWith("B-") })
            } finally {
                vendorA.close()
                vendorB.close()
            }
        }
    }

    private fun startVendor(postgres: PostgreSQLContainer, vendor: String, database: String): ConfigurableApplicationContext =
        SpringApplicationBuilder(PgMockApplication::class.java).run(
            "--server.port=0",
            "--pgmock.vendor=$vendor",
            "--spring.datasource.url=jdbc:postgresql://${postgres.host}:${postgres.firstMappedPort}/$database",
            "--spring.datasource.username=${postgres.username}",
            "--spring.datasource.password=${postgres.password}",
        )

    private fun clientOf(context: ConfigurableApplicationContext): RestClient =
        RestClient.create("http://localhost:${context.environment.getProperty("local.server.port")}")

    private fun approve(client: RestClient, merchantPaymentId: String, amount: Long): JsonNode =
        client.post().uri("/pg/v1/payments")
            .contentType(MediaType.APPLICATION_JSON)
            .header("Idempotency-Key", merchantPaymentId)
            .body(mapOf("merchantPaymentId" to merchantPaymentId, "merchantOrderId" to "order-1", "amount" to amount))
            .retrieve().body(JsonNode::class.java)!!
}
