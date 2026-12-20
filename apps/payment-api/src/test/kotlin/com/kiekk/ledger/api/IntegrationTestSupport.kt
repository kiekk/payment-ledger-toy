package com.kiekk.ledger.api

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
 * 통합 테스트의 공통 부분: 실제 PostgreSQL 과 실제 pg-mock 프로세스.
 * 테스트마다 결제 서버의 DB 와 pg-mock 의 장부·장애 설정을 비운다.
 */
@Import(PostgresTestcontainersConfiguration::class)
abstract class IntegrationTestSupport {

    @Autowired
    lateinit var jdbc: JdbcClient

    val pgMock: PgMockProcess get() = PgMockProcess.shared

    @BeforeEach
    fun cleanAll() {
        // pg-mock 을 먼저 되돌린다. 앞 테스트의 콜백이 다 들어온 뒤에 결제 서버의 DB 를 비우기 위해서다.
        pgMock.reset()
        DatabaseCleaner.truncateAll(jdbc)
    }

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun pgMockProperties(registry: DynamicPropertyRegistry) {
            registry.add("ledger.pg.base-url") { PgMockProcess.shared.baseUrl }
        }
    }
}
