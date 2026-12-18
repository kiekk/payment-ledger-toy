package com.kiekk.ledger.api.wallet

import com.kiekk.ledger.api.invariant.InvariantChecker
import com.kiekk.ledger.testing.DatabaseCleaner
import com.kiekk.ledger.testing.PostgresTestcontainersConfiguration
import com.kiekk.ledger.testing.runConcurrently
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 완료 기준 5~7: 보류(차감). 세 방식 모두 같은 테스트를 통과해야 한다 */
@Import(PostgresTestcontainersConfiguration::class)
@SpringBootTest
class WalletHoldTest {

    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var repository: WalletRepository

    @Autowired
    lateinit var walletService: WalletService

    @Autowired
    lateinit var transactionManager: PlatformTransactionManager

    @Autowired
    lateinit var checker: InvariantChecker

    @Autowired
    lateinit var configuredHoldService: WalletHoldService

    @BeforeEach
    fun clean() {
        DatabaseCleaner.truncateAll(jdbc)
    }

    private fun holdService(type: DeductionStrategyType, maxRetries: Int = 10) =
        holdService(type.create(jdbc), maxRetries)

    private fun holdService(strategy: DeductionStrategy, maxRetries: Int) =
        WalletHoldService(TransactionTemplate(transactionManager), repository, strategy, maxRetries)

    private fun chargedWallet(balance: Long): Wallet = walletService.charge(memberId = 1, balance, "charge-1")

    private fun holdLedgerCount(): Long =
        jdbc.sql("SELECT count(*) FROM wallet_ledger WHERE entry_type = 'HOLD'").query(Long::class.java).single()

    @ParameterizedTest
    @EnumSource(DeductionStrategyType::class)
    fun `보류하면 잔액이 보류 금액으로 옮겨지고 원장에 HOLD 한 줄이 남는다`(type: DeductionStrategyType) {
        val wallet = chargedWallet(10_000)

        val result = holdService(type).hold(wallet.id, "payment-1", 3_000)

        assertEquals(HoldResult.HELD, result)
        val after = repository.findById(wallet.id)!!
        assertEquals(7_000L to 3_000L, after.balance to after.held)
        val ledger = jdbc.sql(
            "SELECT balance_delta, held_delta, ref_type, ref_id FROM wallet_ledger WHERE entry_type = 'HOLD'",
        ).query().singleRow()
        assertEquals(
            mapOf("balance_delta" to -3_000L, "held_delta" to 3_000L, "ref_type" to "PAYMENT", "ref_id" to "payment-1"),
            ledger,
        )
        assertTrue(checker.checkAll().passed)
    }

    @ParameterizedTest
    @EnumSource(DeductionStrategyType::class)
    fun `잔액 전부를 보류할 수 있다`(type: DeductionStrategyType) {
        val wallet = chargedWallet(3_000)

        assertEquals(HoldResult.HELD, holdService(type).hold(wallet.id, "payment-1", 3_000))
        assertEquals(0, repository.findById(wallet.id)!!.balance)
    }

    @ParameterizedTest
    @EnumSource(DeductionStrategyType::class)
    fun `잔액이 모자라면 실패하고 아무것도 바뀌지 않는다`(type: DeductionStrategyType) {
        val wallet = chargedWallet(1_000)

        val result = holdService(type).hold(wallet.id, "payment-1", 1_001)

        assertEquals(HoldResult.INSUFFICIENT_BALANCE, result)
        val after = repository.findById(wallet.id)!!
        assertEquals(1_000L to 0L, after.balance to after.held)
        assertEquals(0, holdLedgerCount())
    }

    @ParameterizedTest
    @EnumSource(DeductionStrategyType::class)
    fun `잔액 부족으로 실패한 결제 참조는 충전 뒤에 다시 보류할 수 있다`(type: DeductionStrategyType) {
        val wallet = chargedWallet(1_000)
        val service = holdService(type)
        service.hold(wallet.id, "payment-1", 3_000)

        walletService.charge(memberId = 1, 5_000, "charge-2")

        assertEquals(HoldResult.HELD, service.hold(wallet.id, "payment-1", 3_000))
    }

    @ParameterizedTest
    @EnumSource(DeductionStrategyType::class)
    fun `같은 결제 참조로 두 번 부르면 한 번만 적용된다`(type: DeductionStrategyType) {
        val wallet = chargedWallet(10_000)
        val service = holdService(type)

        val first = service.hold(wallet.id, "payment-1", 3_000)
        val second = service.hold(wallet.id, "payment-1", 3_000)

        assertEquals(listOf(HoldResult.HELD, HoldResult.ALREADY_HELD), listOf(first, second))
        val after = repository.findById(wallet.id)!!
        assertEquals(7_000L to 3_000L, after.balance to after.held)
        assertEquals(1, holdLedgerCount())
    }

    @ParameterizedTest
    @EnumSource(DeductionStrategyType::class)
    fun `같은 결제 참조로 동시에 10번 불러도 한 번만 적용된다`(type: DeductionStrategyType) {
        val wallet = chargedWallet(10_000)
        val service = holdService(type, maxRetries = 10_000)

        val results = runConcurrently(10) { service.hold(wallet.id, "payment-1", 3_000) }.map { it.getOrThrow() }

        assertEquals(1, results.count { it == HoldResult.HELD })
        assertEquals(9, results.count { it == HoldResult.ALREADY_HELD })
        assertEquals(3_000, repository.findById(wallet.id)!!.held)
        assertTrue(checker.checkAll().passed)
    }

    /** X-1 */
    @ParameterizedTest
    @EnumSource(DeductionStrategyType::class)
    fun `같은 지갑에 보류 100건을 동시에 보내면 잔액이 허용하는 60건만 성공한다`(type: DeductionStrategyType) {
        val wallet = chargedWallet(60 * 100L)
        // 낙관적 락이 재시도 한도 때문에 포기하지 않게 한도를 충분히 크게 둔다.
        val service = holdService(type, maxRetries = 10_000)

        val results = runConcurrently(100, timeoutSeconds = 60) { index -> service.hold(wallet.id, "payment-$index", 100) }
            .map { it.getOrThrow() }

        assertEquals(
            mapOf(HoldResult.HELD to 60, HoldResult.INSUFFICIENT_BALANCE to 40),
            results.groupingBy { it }.eachCount(),
        )
        val after = repository.findById(wallet.id)!!
        assertEquals(0L to 6_000L, after.balance to after.held)
        assertEquals(60, holdLedgerCount())
        val report = checker.checkAll()
        assertTrue(report.passed, report.toString())
    }

    @Test
    fun `충돌이 계속되면 재시도 한도까지만 시도하고 아무것도 남기지 않는다`() {
        val wallet = chargedWallet(10_000)
        var attempts = 0
        val alwaysConflict = DeductionStrategy { _, _ ->
            attempts++
            DeductResult.CONFLICT
        }
        val service = holdService(alwaysConflict, maxRetries = 3)

        val result = service.hold(wallet.id, "payment-1", 3_000)

        assertEquals(HoldResult.CONFLICT, result)
        assertEquals(4, attempts)
        assertEquals(3, service.retryCount.get())
        assertEquals(0, holdLedgerCount())
        assertEquals(10_000, repository.findById(wallet.id)!!.balance)
    }

    @Test
    fun `설정을 주지 않으면 조건부 UPDATE 방식이다`() {
        assertEquals(ConditionalUpdateDeduction::class.java, configuredHoldService.strategyClass)
    }
}
