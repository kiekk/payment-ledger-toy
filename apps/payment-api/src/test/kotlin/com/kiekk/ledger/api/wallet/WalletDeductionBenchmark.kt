package com.kiekk.ledger.api.wallet

import com.kiekk.ledger.api.invariant.InvariantChecker
import com.kiekk.ledger.api.invariant.Invariants
import com.kiekk.ledger.testing.DatabaseCleaner
import com.kiekk.ledger.testing.PostgresTestcontainersConfiguration
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.test.assertTrue

private const val POOL_SIZE = 64

/**
 * 차감 방식 세 가지를 같은 조건에서 잰다 (W-7). `./gradlew :apps:payment-api:benchmark` 로만 돈다.
 * 잔액은 넉넉히 넣어 잔액 부족이 나지 않게 한다. 보려는 것은 같은 지갑에 몰릴 때의 비용이다.
 */
@Tag("benchmark")
@Import(PostgresTestcontainersConfiguration::class)
@SpringBootTest(properties = ["spring.datasource.hikari.maximum-pool-size=$POOL_SIZE"])
class WalletDeductionBenchmark {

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

    data class Run(
        val throughput: Double,
        val p50Ms: Double,
        val p99Ms: Double,
        val retries: Long,
        val gaveUp: Int,
    )

    @Test
    fun `차감 방식별 처리량과 응답 시간`() {
        // 준비 운동: JIT 과 커넥션 풀을 데운다. 결과는 버린다.
        DeductionStrategyType.entries.forEach { run(it, walletCount = 10, threads = 16, totalOps = 2_000) }

        val lines = mutableListOf(
            "| 지갑 수 | 동시 요청 수 | 방식 | 처리량 (건/초) | p50 (ms) | p99 (ms) | 재시도 수 | 포기한 건수 |",
            "|---|---|---|---|---|---|---|---|",
        )
        for (walletCount in WALLET_COUNTS) {
            for (threads in THREAD_COUNTS) {
                for (type in DeductionStrategyType.entries) {
                    val runs = (1..ROUNDS).map { run(type, walletCount, threads, TOTAL_OPS) }
                    lines += "| $walletCount | $threads | $type " +
                        "| ${"%.0f".format(median(runs.map { it.throughput }))} " +
                        "| ${"%.2f".format(median(runs.map { it.p50Ms }))} " +
                        "| ${"%.2f".format(median(runs.map { it.p99Ms }))} " +
                        "| ${"%.0f".format(median(runs.map { it.retries.toDouble() }))} " +
                        "| ${"%.0f".format(median(runs.map { it.gaveUp.toDouble() }))} |"
                    println(lines.last())
                }
            }
        }

        val header = "조건: 실행당 ${TOTAL_OPS}건, ${ROUNDS}회 실행의 중앙값, 커넥션 풀 $POOL_SIZE, " +
            "낙관적 락 재시도 한도 $OPTIMISTIC_MAX_RETRIES, 건당 금액 1"
        val report = File("build/reports/benchmark/wallet-deduction.md")
        report.parentFile.mkdirs()
        report.writeText((listOf(header, "") + lines).joinToString("\n") + "\n")
        println("결과: ${report.absolutePath}")
    }

    /**
     * 비관적 락에서 "충돌"은 실패가 아니라 대기로 나타난다. 잠금 읽기(SELECT ... FOR NO KEY UPDATE)에 걸린 시간을 건마다 잰다.
     * 혼자 돌 때(동시 1건)의 잠금 읽기 p99 를 기준으로 삼고, 그보다 오래 걸린 건을 "기다린 건"으로 센다.
     */
    @Test
    fun `비관적 락이 잠금을 기다린 비율과 시간`() {
        run(DeductionStrategyType.PESSIMISTIC_LOCK, walletCount = 10, threads = 16, totalOps = 2_000)

        val lines = mutableListOf(
            "| 지갑 수 | 동시 요청 수 | 기다린 건의 비율 | 잠금 읽기 p50 (ms) | 잠금 읽기 p99 (ms) | 요청 시간 가운데 잠금 읽기의 비중 | 처리량 (건/초) |",
            "|---|---|---|---|---|---|---|",
        )
        val thresholds = mutableListOf<String>()
        for (walletCount in WALLET_COUNTS) {
            val alone = (1..ROUNDS).map { lockWaits(walletCount, threads = 1) }
            val thresholdNs = median(alone.map { it.waits[(it.waits.size * 99) / 100].toDouble() })
            thresholds += "지갑 ${walletCount}개: ${"%.2f".format(thresholdNs / 1e6)}ms"
            for (threads in listOf(1) + THREAD_COUNTS) {
                val runs = if (threads == 1) alone else (1..ROUNDS).map { lockWaits(walletCount, threads) }
                lines += "| $walletCount | $threads " +
                    "| ${"%.1f".format(median(runs.map { r -> r.waits.count { it > thresholdNs } * 100.0 / r.waits.size }))}% " +
                    "| ${"%.2f".format(median(runs.map { it.waits[it.waits.size / 2] / 1e6 }))} " +
                    "| ${"%.2f".format(median(runs.map { it.waits[(it.waits.size * 99) / 100] / 1e6 }))} " +
                    "| ${"%.0f".format(median(runs.map { it.waits.sum() * 100.0 / it.totalLatencyNs }))}% " +
                    "| ${"%.0f".format(median(runs.map { it.run.throughput }))} |"
                println(lines.last())
            }
        }

        val header = "조건: 실행당 ${TOTAL_OPS}건, ${ROUNDS}회 실행의 중앙값, 커넥션 풀 $POOL_SIZE, 건당 금액 1. " +
            "기다린 건의 기준(혼자 돌 때의 잠금 읽기 p99)은 ${thresholds.joinToString(", ")}"
        val report = File("build/reports/benchmark/wallet-pessimistic-lock-wait.md")
        report.parentFile.mkdirs()
        report.writeText((listOf(header, "") + lines).joinToString("\n") + "\n")
        println("결과: ${report.absolutePath}")
    }

    private class LockWaits(val run: Run, val waits: List<Long>, val totalLatencyNs: Double)

    private fun lockWaits(walletCount: Int, threads: Int): LockWaits {
        val waits = ConcurrentLinkedQueue<Long>()
        val latencySum = AtomicLong()
        val run = run(
            DeductionStrategyType.PESSIMISTIC_LOCK, walletCount, threads, TOTAL_OPS,
            strategy = PessimisticLockDeduction(jdbc) { waits += it },
            onLatency = { latencySum.addAndGet(it) },
        )
        return LockWaits(run, waits.sorted(), latencySum.get().toDouble())
    }

    private fun run(
        type: DeductionStrategyType,
        walletCount: Int,
        threads: Int,
        totalOps: Int,
        strategy: DeductionStrategy = type.create(jdbc),
        onLatency: (Long) -> Unit = {},
    ): Run {
        DatabaseCleaner.truncateAll(jdbc)
        val walletIds = (1..walletCount).map { walletService.charge(it.toLong(), totalOps.toLong(), "charge").id }
        val service = WalletHoldService(
            TransactionTemplate(transactionManager), repository, strategy, OPTIMISTIC_MAX_RETRIES,
        )
        val opsPerThread = totalOps / threads

        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        val futures = (0 until threads).map { thread ->
            pool.submit(
                Callable {
                    // 지갑을 고르는 순서는 방식과 무관하게 같다.
                    val random = Random(thread)
                    val latencies = LongArray(opsPerThread)
                    var gaveUp = 0
                    ready.countDown()
                    start.await()
                    for (i in 0 until opsPerThread) {
                        val walletId = walletIds[random.nextInt(walletIds.size)]
                        val startedAt = System.nanoTime()
                        val result = service.hold(walletId, "b-$thread-$i", 1)
                        latencies[i] = System.nanoTime() - startedAt
                        onLatency(latencies[i])
                        when (result) {
                            HoldResult.HELD -> {}
                            HoldResult.CONFLICT -> gaveUp++
                            else -> error("예상하지 못한 결과: $result")
                        }
                    }
                    latencies to gaveUp
                },
            )
        }
        ready.await()
        val startedAt = System.nanoTime()
        start.countDown()
        val results = futures.map { it.get(5, TimeUnit.MINUTES) }
        val elapsedSeconds = (System.nanoTime() - startedAt) / 1e9
        pool.shutdown()

        // 빠르더라도 틀리면 의미가 없다.
        listOf(Invariants.V1, Invariants.V2).forEach { assertTrue(checker.check(it).passed, it.id) }

        val latencies = results.flatMap { it.first.asList() }.sorted()
        return Run(
            throughput = latencies.size / elapsedSeconds,
            p50Ms = latencies[latencies.size / 2] / 1e6,
            p99Ms = latencies[(latencies.size * 99) / 100] / 1e6,
            retries = service.retryCount.get(),
            gaveUp = results.sumOf { it.second },
        )
    }

    private fun median(values: List<Double>): Double = values.sorted()[values.size / 2]

    companion object {
        const val OPTIMISTIC_MAX_RETRIES = 10
        const val TOTAL_OPS = 6_400
        const val ROUNDS = 3
        val WALLET_COUNTS = listOf(1, 100)
        val THREAD_COUNTS = listOf(4, 16, 64)
    }
}
