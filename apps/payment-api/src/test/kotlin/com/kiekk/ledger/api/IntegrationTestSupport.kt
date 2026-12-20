package com.kiekk.ledger.api

import com.kiekk.ledger.api.pg.VendorHealth
import com.kiekk.ledger.testing.DatabaseCleaner
import com.kiekk.ledger.testing.PgMockProcess
import com.kiekk.ledger.testing.PostgresTestcontainersConfiguration
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

/**
 * 통합 테스트의 공통 부분: 실제 PostgreSQL 과 실제 pg-mock 프로세스 2개(벤더 A, B).
 * 가중치가 A 100, B 0 이라서 A 가 차단되지 않는 한 모든 결제가 A 로 간다.
 * 테스트마다 결제 서버의 DB 와 pg-mock 의 장부·장애 설정을 비우고 벤더 건강 판정을 되돌린다.
 */
@Import(PostgresTestcontainersConfiguration::class, TestClockConfiguration::class)
abstract class IntegrationTestSupport {

    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var vendorHealth: VendorHealth

    /** 벤더 건강 판정이 보는 시계. 테스트가 옮기기 전에는 멈춰 있다 */
    @Autowired
    lateinit var clock: MutableClock

    val pgMock: PgMockProcess get() = PgMockProcess.shared
    val pgMockB: PgMockProcess get() = PgMockProcess.sharedB

    @BeforeEach
    fun cleanAll() {
        // pg-mock 을 먼저 되돌린다. 앞 테스트의 콜백이 다 들어온 뒤에 결제 서버의 DB 를 비우기 위해서다.
        pgMock.reset()
        pgMockB.reset()
        vendorHealth.reset()
        DatabaseCleaner.truncateAll(jdbc)
    }

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun pgMockProperties(registry: DynamicPropertyRegistry) {
            registry.add("ledger.pg.vendors[0].name") { "A" }
            registry.add("ledger.pg.vendors[0].base-url") { PgMockProcess.shared.baseUrl }
            registry.add("ledger.pg.vendors[0].weight") { 100 }
            registry.add("ledger.pg.vendors[1].name") { "B" }
            registry.add("ledger.pg.vendors[1].base-url") { PgMockProcess.sharedB.baseUrl }
            registry.add("ledger.pg.vendors[1].weight") { 0 }
        }
    }
}
