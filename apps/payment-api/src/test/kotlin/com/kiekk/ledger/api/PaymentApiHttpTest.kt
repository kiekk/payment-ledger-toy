package com.kiekk.ledger.api

import com.kiekk.ledger.testing.DatabaseCleaner
import com.kiekk.ledger.testing.PostgresTestcontainersConfiguration
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.web.client.RestClient
import kotlin.test.assertEquals

@Import(PostgresTestcontainersConfiguration::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PaymentApiHttpTest {

    @Value("\${local.server.port}")
    var port: Int = 0

    @Autowired
    lateinit var jdbc: JdbcClient

    private val client: RestClient by lazy { RestClient.create("http://localhost:$port") }

    @BeforeEach
    fun clean() {
        DatabaseCleaner.truncateAll(jdbc)
    }

    @Test
    fun `health 가 UP 을 돌려준다`() {
        val body = client.get().uri("/actuator/health").retrieve().body(Map::class.java)!!

        assertEquals("UP", body["status"])
    }

    @Test
    fun `불변식 검사 엔드포인트가 불변식별 결과를 돌려준다`() {
        val body = client.get().uri("/internal/invariants").retrieve().body(Map::class.java)!!

        assertEquals(true, body["passed"])
        val results = body["results"] as List<*>
        assertEquals(listOf("V1", "V2"), results.map { (it as Map<*, *>)["id"] })
    }

    @Test
    fun `깨진 데이터가 있으면 엔드포인트가 위반 목록을 돌려준다`() {
        jdbc.sql("INSERT INTO wallet (member_id, balance) VALUES (1, 100)").update()

        val body = client.get().uri("/internal/invariants").retrieve().body(Map::class.java)!!

        assertEquals(false, body["passed"])
        val v1 = (body["results"] as List<*>).map { it as Map<*, *> }.single { it["id"] == "V1" }
        assertEquals(false, v1["passed"])
        assertEquals(1, (v1["violations"] as List<*>).size)
    }
}
