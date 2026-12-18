package com.kiekk.ledger.api.wallet

import com.kiekk.ledger.testing.PostgresTestcontainersConfiguration
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import kotlin.test.assertEquals

/** 완료 기준 6: 설정 값 하나로 차감 방식을 바꾼다 */
@Import(PostgresTestcontainersConfiguration::class)
@SpringBootTest(properties = ["ledger.wallet.deduction-strategy=PESSIMISTIC_LOCK"])
class WalletStrategyConfigTest {

    @Autowired
    lateinit var holdService: WalletHoldService

    @Test
    fun `설정한 차감 방식이 쓰인다`() {
        assertEquals(PessimisticLockDeduction::class.java, holdService.strategyClass)
    }
}
