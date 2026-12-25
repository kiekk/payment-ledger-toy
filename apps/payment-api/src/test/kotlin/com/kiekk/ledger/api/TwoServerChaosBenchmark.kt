package com.kiekk.ledger.api

import com.kiekk.ledger.testing.DatabaseCleaner
import com.kiekk.ledger.testing.KafkaTestcontainer
import com.kiekk.ledger.testing.POSTGRES_IMAGE
import com.kiekk.ledger.testing.PaymentApiProcess
import com.kiekk.ledger.testing.PgMockProcess
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.OffsetSpec
import org.apache.kafka.common.TopicPartition
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.assertTrue

/**
 * 8단계 시험: 결제 서버 2대, pg-mock 2개, 확률 장애, 벤더 A 전체 장애 구간, 서버 강제 종료(SIGKILL)와 정상 종료(SIGTERM).
 * 결제 8,000건과 그중 승인된 것의 4분의 1에 대한 환불을 두 서버에 번갈아 보내고, 다 끝난 뒤 불변식 위반이 0 인지 본다.
 *
 * 한 번 도는 시간을 줄이려고 기한을 줄여서 띄운다(아래 [serverArgs]). 기본 설정은 그대로다.
 * 빌드에서는 빠진다: ./gradlew :apps:payment-api:benchmark --tests '*TwoServerChaos*'
 */
@Tag("benchmark")
class TwoServerChaosBenchmark {

    private val json = JsonMapper()
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build()
    private val counts = ConcurrentHashMap<String, AtomicInteger>()
    private val notes = ConcurrentLinkedQueue<String>()

    private fun count(key: String) = counts.computeIfAbsent(key) { AtomicInteger() }.incrementAndGet()

    @Test
    fun `WAIT 정책으로 결제와 환불 1만 건을 서버 2대로 처리한다`() = run("WAIT")

    @Test
    fun `RETRY_OTHER_VENDOR 정책으로 결제와 환불 1만 건을 서버 2대로 처리한다`() = run("RETRY_OTHER_VENDOR")

    @Test
    fun `콜백을 Kafka 로 받으면서 결제와 환불 1만 건을 서버 2대로 처리한다`() = run("WAIT", kafka = true)

    // 아래 둘은 처리하는 스레드 수를 Kafka 의 소비자 수(서버마다 3)에 맞춘 것이다. DB 큐는 부수효과 워커도 3으로 맞춘다.
    @Test
    fun `DB 큐의 워커를 3으로 맞추고 결제와 환불 1만 건을 서버 2대로 처리한다`() =
        run("WAIT", name = "DB_QUEUE-3", extraArgs = listOf("--ledger.callback.worker.concurrency=3", "--ledger.side-effect.worker.concurrency=3", "--logging.level.com.kiekk.ledger.api.callback.CallbackWorker=DEBUG"))

    @Test
    fun `콜백을 메모리 큐로 넘기면서 결제와 환불 1만 건을 서버 2대로 처리한다`() = run(
        "WAIT",
        name = "MEMORY_QUEUE-3",
        memoryQueue = true,
        // 큐가 넘쳐서 남는 것과 죽어서 남는 것을 가르려고 큐를 넉넉히 잡는다.
        extraArgs = listOf("--ledger.callback.transport=MEMORY_QUEUE", "--ledger.callback.memory-queue.workers=3", "--ledger.callback.memory-queue.capacity=100000"),
    )

    // 롤링 배포: 벤더 장애와 강제 종료 없이, 두 서버를 번갈아 정상 종료하고 다시 띄우기를 되풀이한다.
    @Test
    fun `부하 중에 서버를 한 대씩 내렸다 올리기를 6번 반복한다`() = run("WAIT", name = "ROLLING", rolling = true)

    // 결제와 환불에 지갑 간 송금을 섞는다. 다섯 건에 한 번, 결제한 회원이 다음 회원에게 보낸다.
    @Test
    fun `송금을 섞어 결제와 환불 1만 건을 서버 2대로 처리한다`() = run("WAIT", name = "TRANSFER", transfers = true)

    private var transfers = false

    // 롤링 배포에 로드밸런서 흉내를 넣는다. 시험 도구가 준비 상태를 0.1초마다 읽어 준비된 서버로만 보내고,
    // 서버는 종료 신호를 받은 뒤 1초 동안 준비 상태만 내린 채 요청을 받는다.
    @Test
    fun `준비 상태를 보고 보내면서 부하 중에 서버를 한 대씩 내렸다 올리기를 6번 반복한다`() =
        run("WAIT", name = "ROLLING-READINESS", rolling = true, readiness = true, extraArgs = listOf("--ledger.shutdown.drain-delay=1s"))

    /** 준비 상태를 읽는 방식일 때만 쓴다. 서버의 주소와 마지막으로 읽은 준비 상태 */
    private var readiness = false
    private val ready = ConcurrentHashMap<String, Boolean>()

    private var rolling = false

    /** 내려간 서버의 카운터는 사라지므로, 내리기 직전에 읽어 여기에 더해 둔다 */
    private val tokenMismatches = AtomicInteger()
    private val oldestAgeMax = ConcurrentHashMap<String, Double>()

    /** 메모리 큐로 넘길 때는 수신함에 남은 행을 아무도 집지 않는다. 다 끝났는지 볼 때 수신함을 빼고 본다 */
    private var memoryQueue = false

    /** Kafka 로 받을 때의 토픽 앞부분과 소비자 그룹. 실행마다 새로 만든다 */
    private var kafkaName = ""

    private fun kafkaArgs() = listOf(
        "--ledger.callback.transport=KAFKA", "--spring.kafka.bootstrap-servers=${KafkaTestcontainer.bootstrapServers}",
        "--ledger.callback.kafka.topic-prefix=$kafkaName", "--ledger.callback.kafka.group-id=$kafkaName",
        "--ledger.callback.kafka.backoff-base=500ms", "--ledger.callback.kafka.max-attempts=8",
        // 죽은 소비자의 파티션이 넘어가기까지의 시간. DB 큐의 리스(10초)와 맞춘다.
        "--spring.kafka.consumer.properties.session.timeout.ms=10000", "--spring.kafka.consumer.properties.heartbeat.interval.ms=3000",
    )

    private fun serverArgs(policy: String) = listOf(
        "--spring.datasource.url=${postgres.jdbcUrl}", "--spring.datasource.username=${postgres.username}", "--spring.datasource.password=${postgres.password}",
        "--ledger.pg.vendors[0].name=A", "--ledger.pg.vendors[0].base-url=${PgMockProcess.shared.baseUrl}", "--ledger.pg.vendors[0].weight=90",
        "--ledger.pg.vendors[1].name=B", "--ledger.pg.vendors[1].base-url=${PgMockProcess.sharedB.baseUrl}", "--ledger.pg.vendors[1].weight=10",
        "--ledger.pg.pending-policy=$policy",
        // 아래는 시험 시간을 줄이려고 기본값보다 짧게 잡은 값이다.
        "--ledger.pg.read-timeout=1s",
        "--ledger.pg.health.window=3s", "--ledger.pg.health.sustain=2s", "--ledger.pg.health.open-for=5s", "--ledger.pg.health.recovery-step-hold=1s",
        "--ledger.recovery.interval=1s", "--ledger.recovery.requested-grace=5s", "--ledger.recovery.give-up-after=15s",
        "--ledger.callback.worker.poll-interval=1s", "--ledger.callback.worker.lease=10s", "--ledger.callback.worker.backoff-base=500ms", "--ledger.callback.worker.max-attempts=8",
        "--ledger.side-effect.worker.poll-interval=1s", "--ledger.side-effect.worker.lease=10s", "--ledger.side-effect.worker.backoff-base=500ms", "--ledger.side-effect.worker.max-attempts=10",
        "--ledger.reconciliation.enabled=false",
        "--spring.lifecycle.timeout-per-shutdown-phase=10s",
    )

    private fun run(
        policy: String,
        kafka: Boolean = false,
        name: String = if (kafka) "KAFKA" else policy,
        memoryQueue: Boolean = false,
        rolling: Boolean = false,
        transfers: Boolean = false,
        readiness: Boolean = false,
        extraArgs: List<String> = emptyList(),
    ) {
        this.readiness = readiness
        ready.clear()
        this.rolling = rolling
        this.transfers = transfers
        tokenMismatches.set(0)
        oldestAgeMax.clear()
        kafkaName = if (kafka) "chaos-${System.currentTimeMillis()}" else ""
        this.memoryQueue = memoryQueue
        counts.clear()
        notes.clear()
        val pgMocks = listOf(PgMockProcess.shared, PgMockProcess.sharedB)
        pgMocks.forEach { it.reset() }
        DatabaseCleaner.truncateAll(jdbc)
        val logOffsets = listOf("api-1", "api-2").associateWith { serverLog(it).length }
        val servers = listOf("api-1", "api-2").map { PaymentApiProcess(it, serverArgs(policy) + (if (kafka) kafkaArgs() else emptyList()) + extraArgs) }
        servers.forEach { it.start() }
        try {
            pgMocks.forEach {
                send("PUT", "${it.baseUrl}/pg/admin/chaos", """{"seed":7,"slowDelayMs":300,"callbackDelayMs":500,"probabilities":{
                    "DECLINE_LIMIT":0.03,"TIMEOUT_NOT_PROCESSED":0.01,"TIMEOUT_PROCESSED":0.01,"SERVER_ERROR":0.02,"SLOW":0.02,
                    "CALLBACK_DUPLICATE":0.05,"CALLBACK_DROP":0.05,"CALLBACK_DELAY":0.05}}""")
            }
            (1..MEMBERS).forEach { member ->
                send("POST", "${servers[0].baseUrl}/api/v1/wallets/charge", """{"amount":5000000}""", member, "charge-$member")
            }

            val startedAt = System.nanoTime()
            // 10초마다 어디에 얼마나 밀려 있는지 적는다: pg-mock 이 아직 못 보낸 콜백, 결제 서버가 받아 두고 처리 못 한 콜백과 부수효과.
            val backlog = ConcurrentLinkedQueue<String>()
            val sampler = thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        Thread.sleep(10_000)
                        val unsent = pgMocks.map { json.readTree(send("GET", "${it.baseUrl}/pg/admin/callbacks/pending").second)["pending"].asInt() }
                        backlog += "| t+%03ds | %d / %d | %d | %d |".format(secondsSince(startedAt), unsent[0], unsent[1], queued(), unsettled())
                    }
                }
            }
            // 가장 오래된 미처리 건의 나이를 1초마다 읽어 최댓값을 남긴다. 응답하는 서버 아무 데서나 읽는다(DB 기준이라 같다).
            val ageSampler = thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        Thread.sleep(1_000)
                        METRIC_QUEUES.forEach { queue ->
                            servers.firstNotNullOfOrNull { metric(it, "ledger.queue.oldest.unfinished.age", queue) }
                                ?.let { age -> oldestAgeMax.merge(queue, age, ::maxOf) }
                        }
                    }
                }
            }
            val readinessPoller = thread(isDaemon = true) {
                runCatching {
                    while (readiness) {
                        servers.forEach { server ->
                            ready[server.baseUrl] = runCatching { send("GET", "${server.baseUrl}/actuator/health/readiness").first == 200 }.getOrDefault(false)
                        }
                        Thread.sleep(100)
                    }
                }
            }
            val pool = Executors.newFixedThreadPool(48)
            val paid = AtomicInteger()
            val disturbances = thread { disturb(servers, paid, policy) }
            for (i in 1..PAYMENTS) {
                pool.execute {
                    runCatching { payAndMaybeCancel(servers, i, pool) }.onFailure { count("시험 도구 오류 ${it.javaClass.simpleName}") }
                    paid.incrementAndGet()
                }
                // 초당 150건쯤으로 보낸다. 장애 구간과 종료가 부하 한가운데에 들어가게 하려는 것이다.
                Thread.sleep(6)
            }
            disturbances.join()
            // 환불은 결제 작업 안에서 뒤늦게 들어오므로 큐가 빌 때까지 기다린다.
            while (paid.get() < PAYMENTS || (pool as java.util.concurrent.ThreadPoolExecutor).let { it.activeCount > 0 || it.queue.isNotEmpty() }) Thread.sleep(100)
            pool.shutdown()
            pool.awaitTermination(60, TimeUnit.SECONDS)
            val requestSeconds = secondsSince(startedAt)

            val drainStartedAt = System.nanoTime()
            val drained = drain(pgMocks, Duration.ofSeconds(420))
            val drainSeconds = secondsSince(drainStartedAt)

            // 마지막 그물. 두 서버에 같은 벤더의 대사를 동시에 시킨다.
            val today = LocalDate.now(ZoneOffset.UTC)
            val reconcileA = servers.map { server -> java.util.concurrent.CompletableFuture.supplyAsync { send("POST", "${server.baseUrl}/internal/reconciliations?vendor=A&date=$today").first } }.map { it.get() }
            val reconcileB = send("POST", "${servers[0].baseUrl}/internal/reconciliations?vendor=B&date=$today").first
            drain(pgMocks, Duration.ofSeconds(60))

            sampler.interrupt()
            ageSampler.interrupt()
            readinessPoller.interrupt()
            servers.forEach { addTokenMismatches(it) }
            val invariants = json.readTree(send("GET", "${servers[0].baseUrl}/internal/invariants").second)
            val violations = invariants["results"].flatMap { it["violations"].toList() }.map { "${it["invariantId"].asString()} ${it["subject"].asString()} ${it["detail"].asString()}" }

            val report = buildString {
                appendLine("## $name")
                appendLine()
                appendLine("- 요청을 보낸 시간 ${requestSeconds}초, 그 뒤 남은 건이 모두 끝나기까지 ${drainSeconds}초 (끝남: $drained)")
                appendLine("- 불변식 V1~V10: ${if (invariants["passed"].asBoolean()) "위반 0" else "위반 ${violations.size}건"}")
                violations.take(20).forEach { appendLine("  - $it") }
                appendLine("- 대사: 벤더 A 를 두 서버에 동시에 요청한 응답 $reconcileA, 벤더 B $reconcileB")
                notes.forEach { appendLine("- $it") }
                appendLine("- 승인 요청부터 그 결제의 첫 콜백 조회까지(ms): ${callbackDelay()}")
                appendLine("- 끝내 5xx 로 끝난 요청: ${counts.filterKeys { key -> key.substringAfterLast(' ').toIntOrNull()?.let { it >= 500 } == true }.values.sumOf { it.get() }}건")
                appendLine("- 선점 토큰 불일치로 롤백한 수(두 서버, 다시 띄우기 전 값 포함): ${tokenMismatches.get()}")
                appendLine("- 가장 오래된 미처리 건의 나이 최댓값(초, 1초마다 읽음): ${METRIC_QUEUES.joinToString { "$it ${"%.1f".format(oldestAgeMax[it] ?: 0.0)}" }}")
                workerSummary(logOffsets)?.let { appendLine("- 콜백 워커(두 서버의 로그): $it") }
                if (kafka) appendLine("- 포기 토픽에 쌓인 콜백: ${deadLetterCount()}건")
                appendLine("- 끝까지 처리되지 않고 수신함에 남은 콜백: ${inboxLeft()}")
                appendLine()
                appendLine("**밀린 양 (10초마다)**")
                appendLine()
                appendLine("| 시각 | pg-mock 이 못 보낸 콜백 A / B | 받아 두고 처리 못 한 것 | 확정 안 된 결제 |")
                appendLine("|---|---|---|---|")
                backlog.forEach { appendLine(it) }
                appendLine()
                table("요청과 응답", counts.toSortedMap().map { it.key to it.value.get() })
                if (transfers) {
                    table(
                        "송금",
                        rows("SELECT '송금 기록', count(*) FROM wallet_transfer") +
                            rows("SELECT '원장 ' || entry_type, count(*) FROM wallet_ledger WHERE ref_type = 'TRANSFER' GROUP BY 1 ORDER BY 1"),
                    )
                }
                table("결제의 최종 상태 (벤더별)", rows("SELECT pg_vendor || ' ' || status, count(*) FROM payment GROUP BY 1 ORDER BY 1"))
                table("실패 사유", rows("SELECT COALESCE(failure_reason, '-'), count(*) FROM payment WHERE status = 'FAILED' GROUP BY 1 ORDER BY 2 DESC"))
                table("PG 호출 (누가, 무엇을, 결과)", rows("SELECT caller || ' ' || operation || ' ' || result, count(*) FROM payment_attempt GROUP BY 1 ORDER BY 1"))
                table("PG 호출 평균 시간(ms)", rows("SELECT caller || ' ' || operation, round(avg(elapsed_ms)) FROM payment_attempt GROUP BY 1 ORDER BY 1"))
                table(
                    "콜백 처리의 PG 조회 수 (첫 PG 호출부터 10초 단위)",
                    rows(
                        """
                        SELECT 't+' || lpad((floor(extract(epoch FROM created_at - (SELECT min(created_at) FROM payment_attempt)) / 10) * 10)::int::text, 3, '0') || 's', count(*)
                        FROM payment_attempt WHERE caller = 'CALLBACK' GROUP BY 1 ORDER BY 1
                        """.trimIndent(),
                    ),
                )
                table("벤더 상태 변경 (서버, 벤더, 바뀐 상태)", rows("SELECT instance || ' ' || pg_vendor || ' -> ' || to_state, count(*) FROM vendor_health_event GROUP BY 1 ORDER BY 1"))
                table("콜백 수신함 (상태, 처리한 서버)", rows("SELECT status || ' ' || COALESCE(claimed_by, '-') || COALESCE(' ' || last_error, ''), count(*) FROM pg_callback_inbox GROUP BY 1 ORDER BY 1"))
                table("부수효과 (상태, 처리한 서버)", rows("SELECT status || ' ' || COALESCE(claimed_by, '-') || COALESCE(' ' || last_error, ''), count(*) FROM side_effect GROUP BY 1 ORDER BY 1"))
                table("대사가 찾은 차이", rows("SELECT r.pg_vendor || ' ' || d.kind || ' ' || d.handling, count(*) FROM reconciliation_diff d JOIN reconciliation_run r ON r.id = d.run_id GROUP BY 1 ORDER BY 1"))
            }
            println(report)
            File("build/reports/benchmark").mkdirs()
            File("build/reports/benchmark/two-server-chaos-$name.md").writeText(report)

            assertTrue(drained, "남은 건이 기한 안에 끝나지 않았다")
            assertTrue(invariants["passed"].asBoolean(), violations.toString())
        } finally {
            servers.forEach { it.kill() }
        }
    }

    /** 부하 중에 벤더 장애, 서버 강제 종료, 서버 정상 종료를 차례로 일으킨다 */
    private fun disturb(servers: List<PaymentApiProcess>, paid: AtomicInteger, policy: String) {
        fun awaitPaid(n: Int) { while (paid.get() < n) Thread.sleep(50) }

        if (rolling) {
            repeat(6) { round ->
                awaitPaid(1_000 * (round + 1))
                val server = servers[round % 2]
                val name = "api-${round % 2 + 1}"
                addTokenMismatches(server)
                val took = server.terminate()
                notes += "결제 ${1_000 * (round + 1)}건째에 $name 을 SIGTERM. ${took?.toMillis()?.let { "${it}ms 뒤에 내려감" } ?: "60초 안에 내려가지 않음"}. " +
                    "내려간 직후 $name 이 선점한 채 남긴 행 ${processingClaimedBy(name)}건, 확정 못 한 결제 ${unsettled()}건"
                Thread.sleep(3_000)
                val startedAt = System.nanoTime()
                server.start()
                notes += "$name 을 다시 띄우는 데 ${(System.nanoTime() - startedAt) / 1_000_000}ms"
            }
            return
        }

        awaitPaid(2_000)
        send("PUT", "${PgMockProcess.shared.baseUrl}/pg/admin/outage", """{"startsAt":"${Instant.now()}","endsAt":"${Instant.now().plusSeconds(12)}","fault":"SERVER_ERROR"}""")
        notes += "결제 2,000건째에 벤더 A 전체 장애 12초"

        awaitPaid(4_500)
        servers[1].kill()
        Thread.sleep(300)
        val orphaned = processingClaimedBy("api-2")
        notes += "결제 4,500건째에 api-2 를 SIGKILL. 그 순간 api-2 가 선점한 채 남긴 행 ${orphaned}건, 확정 못 한 결제 ${unsettled()}건" +
            if (kafkaName.isEmpty()) "" else ", 토픽에 남은 콜백 ${kafkaLag()}건"
        Thread.sleep(8_000)
        servers[1].start()

        awaitPaid(6_500)
        val logBefore = serverLog("api-1").length
        val took = servers[0].terminate()
        notes += "결제 6,500건째에 api-1 을 SIGTERM. ${took?.toMillis()?.let { "${it}ms 뒤에 내려감" } ?: "60초 안에 내려가지 않음"}. 내려간 직후 api-1 이 선점한 채 남긴 행 ${processingClaimedBy("api-1")}건"
        if (memoryQueue) {
            val left = Regex("메모리 큐에 콜백 (\\d+)건을 남기고").find(serverLog("api-1").drop(logBefore))?.groupValues?.get(1) ?: "0"
            notes += "api-1 이 내려가면서 비우지 못했다고 남긴 콜백 ${left}건"
        }
        Thread.sleep(3_000)
        servers[0].start()
    }

    private fun payAndMaybeCancel(servers: List<PaymentApiProcess>, i: Int, pool: java.util.concurrent.ExecutorService) {
        val member = i % MEMBERS + 1
        // 열 건에 한 건은 포인트만, 세 건에 한 건은 카드와 포인트를 같이 쓴다.
        val (card, point) = when {
            i % 10 == 0 -> 0 to 700
            i % 3 == 0 -> 1_000 + i % 7 * 100 to 500
            else -> 1_000 + i % 7 * 100 to 0
        }
        val body = """{"orderId":"order-$i","cardAmount":$card,"pointAmount":$point}"""
        val (status, response) = request(servers, i, "POST", "/api/v1/payments", body, member, "key-$i")
        count("결제 $status")

        // 같은 요청의 재전송과, 같은 주문에 대한 다른 요청을 섞는다.
        if (i % 20 == 0) count("같은 멱등 키 재전송 ${request(servers, i + 1, "POST", "/api/v1/payments", body, member, "key-$i").first}")
        if (i % 33 == 0) count("같은 주문 다른 키 ${request(servers, i + 1, "POST", "/api/v1/payments", body, member, "key-$i-again").first}")

        if (transfers && i % 5 == 0) {
            val transfer = """{"toMemberId":${member % MEMBERS + 1},"amount":100}"""
            count("송금 ${request(servers, i, "POST", "/api/v1/wallets/transfer", transfer, member, "transfer-$i").first}")
            if (i % 50 == 0) count("같은 멱등 키 송금 재전송 ${request(servers, i + 1, "POST", "/api/v1/wallets/transfer", transfer, member, "transfer-$i").first}")
        }

        if (status == 200 && i % 4 == 0) {
            val node = json.readTree(response)
            if (node["status"].asString() == "APPROVED") {
                val paymentId = node["paymentId"].asLong()
                pool.execute {
                    runCatching { count("환불 ${request(servers, i + 1, "POST", "/api/v1/payments/$paymentId/cancel", null, member, null).first}") }
                        .onFailure { count("시험 도구 오류 ${it.javaClass.simpleName}") }
                }
            }
        }
    }

    /** 서버를 번갈아 부른다. 연결이 안 되면(죽었거나 내려가는 중) 회원이 다시 누른 것처럼 다른 서버로 같은 요청을 보낸다 */
    private fun request(servers: List<PaymentApiProcess>, turn: Int, method: String, path: String, body: String?, member: Int, key: String?): Pair<Int, String> {
        repeat(100) { attempt ->
            // 준비 상태를 읽는 방식이면 준비된 서버로만 보낸다. 준비된 서버가 없으면 아무 데나 보낸다.
            val candidates = servers.filter { !readiness || ready[it.baseUrl] == true }.ifEmpty { servers }
            val server = candidates[(turn + attempt) % candidates.size]
            try {
                val result = send(method, server.baseUrl + path, body, member, key)
                // 내려가는 중인 서버는 503 으로 새 요청을 거절한다.
                if (result.first != 503 || attempt > 3) return result
                count("서버가 거절(503)해서 다시 보냄")
            } catch (e: IOException) {
                count("연결 실패로 다른 서버에 다시 보냄")
                Thread.sleep(100)
            }
        }
        error("두 서버 모두 응답하지 않는다")
    }

    private fun send(method: String, url: String, body: String? = null, member: Int? = null, key: String? = null): Pair<Int, String> {
        val builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15))
            .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
            .header("Content-Type", "application/json")
        member?.let { builder.header("X-Member-Id", it.toString()) }
        key?.let { builder.header("Idempotency-Key", it) }
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        return response.statusCode() to response.body()
    }

    /** 확정 안 된 결제, 대기열에 남은 행, pg-mock 이 아직 못 보낸 콜백이 모두 없어질 때까지 기다린다 */
    private fun drain(pgMocks: List<PgMockProcess>, timeout: Duration): Boolean {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (System.nanoTime() < deadline) {
            pgMocks.forEach { it.awaitCallbacksDelivered(Duration.ofSeconds(60)) }
            if (unsettled() == 0 && queued() == 0) return true
            Thread.sleep(500)
        }
        notes += "기한 뒤에도 남은 것: 확정 안 된 결제 ${unsettled()}건, 대기열 ${queued()}건"
        return false
    }

    private fun unsettled(): Int =
        jdbc.sql("SELECT count(*) FROM payment WHERE status IN ('REQUESTED', 'UNKNOWN', 'CANCEL_REQUESTED')").query(Int::class.java).single()

    /** 승인 요청을 기록한 때부터 그 결제의 콜백을 처리하며 PG 를 조회한 때까지. PG 가 콜백을 보내는 시간도 들어 있다 */
    private fun callbackDelay(): String = jdbc.sql(
        """
        SELECT 'p50 ' || round(percentile_cont(0.5) WITHIN GROUP (ORDER BY gap)) || ', p95 ' || round(percentile_cont(0.95) WITHIN GROUP (ORDER BY gap))
            || ', 최대 ' || round(max(gap)) || ' (' || count(*) || '건)'
        FROM (
            SELECT extract(epoch FROM min(c.created_at) - min(r.created_at)) * 1000 AS gap
            FROM payment_attempt r JOIN payment_attempt c ON c.payment_id = r.payment_id AND c.caller = 'CALLBACK' AND c.result <> 'UNKNOWN'
            WHERE r.caller = 'REQUEST' AND r.operation = 'APPROVE'
            GROUP BY r.payment_id
        ) t
        """.trimIndent(),
    ).query(String::class.java).single()

    private fun <T> kafkaAdmin(block: (Admin) -> T): T =
        Admin.create(mapOf<String, Any>("bootstrap.servers" to KafkaTestcontainer.bootstrapServers)).use(block)

    private fun endOffsets(admin: Admin, dlt: Boolean): Map<TopicPartition, Long> {
        val topics = admin.listTopics().names().get().filter { it.startsWith("$kafkaName.") && it.endsWith(".dlt") == dlt }
        val partitions = admin.describeTopics(topics).allTopicNames().get().flatMap { (topic, d) -> d.partitions().map { TopicPartition(topic, it.partition()) } }
        return admin.listOffsets(partitions.associateWith { OffsetSpec.latest() }).all().get().mapValues { it.value.offset() }
    }

    /** 토픽에 들어왔지만 아직 처리(오프셋 커밋)되지 않은 콜백 수 */
    private fun kafkaLag(): Int = if (kafkaName.isEmpty()) 0 else kafkaAdmin { admin ->
        val committed = admin.listConsumerGroupOffsets(kafkaName).partitionsToOffsetAndMetadata().get()
        endOffsets(admin, dlt = false).entries.sumOf { (partition, end) -> end - (committed[partition]?.offset() ?: 0) }.toInt()
    }

    private fun deadLetterCount(): Long = kafkaAdmin { admin -> endOffsets(admin, dlt = true).values.sum() }

    /** actuator 지표 값 하나. 서버가 응답하지 않으면 null 이다 */
    private fun metric(server: PaymentApiProcess, name: String, queue: String): Double? = runCatching {
        val (status, body) = send("GET", "${server.baseUrl}/actuator/metrics/$name?tag=queue:$queue")
        if (status == 200) json.readTree(body)["measurements"][0]["value"].asDouble() else null
    }.getOrNull()

    private fun addTokenMismatches(server: PaymentApiProcess) {
        METRIC_QUEUES.forEach { queue -> metric(server, "ledger.queue.claim.token.mismatch", queue)?.let { tokenMismatches.addAndGet(it.toInt()) } }
    }

    /**
     * 워커가 DEBUG 로 남긴 처리 기록(스레드 하나가 한 번 돈 것마다 한 줄)을 모은다. 기록이 없으면 null 이다.
     * 도는 동안 일한 비율은 선점과 처리에 쓴 시간을, 처리한 것이 있는 기록의 전체 시간으로 나눈 값이다.
     */
    private fun workerSummary(logOffsets: Map<String, Int>): String? {
        val pattern = Regex("콜백 처리 items=(\\d+) claims=(\\d+) claimMs=(\\d+) wallMs=(\\d+) itemSumMs=(\\d+) itemMaxMs=(\\d+)")
        val runs = logOffsets.flatMap { (server, offset) -> pattern.findAll(serverLog(server).drop(offset)).map { m -> m.groupValues.drop(1).map { it.toLong() } } }
        val busy = runs.filter { it[0] > 0 }
        if (busy.isEmpty()) return null
        val items = busy.sumOf { it[0] }
        return "처리 ${items}건, 선점 ${runs.sumOf { it[1] }}번에 ${runs.sumOf { it[2] } / 1000}초(한 번 평균 ${"%.1f".format(runs.sumOf { it[2] }.toDouble() / runs.sumOf { it[1] })}ms), " +
            "건별 처리 시간의 합 ${busy.sumOf { it[4] } / 1000}초(한 건 평균 ${busy.sumOf { it[4] } / items}ms, 가장 느린 건 ${busy.maxOf { it[5] }}ms), " +
            "처리한 것이 있는 기록 ${busy.size}개의 전체 시간 ${busy.sumOf { it[3] } / 1000}초"
    }

    private fun serverLog(server: String): String = File("build/payment-api-$server.log").takeIf { it.isFile }?.readText() ?: ""

    private fun inboxLeft(): String {
        val left = rows("SELECT status, count(*) FROM pg_callback_inbox WHERE status IN ('PENDING', 'RETRY', 'PROCESSING') GROUP BY 1 ORDER BY 1")
        return "${left.sumOf { it.second }}건" + if (left.isEmpty()) "" else left.joinToString(prefix = " (", postfix = ")") { "${it.first} ${it.second}" }
    }

    private fun queued(): Int = kafkaLag() + QUEUES.filterNot { memoryQueue && it == "pg_callback_inbox" }.sumOf { jdbc.sql("SELECT count(*) FROM $it WHERE status IN ('PENDING', 'RETRY', 'PROCESSING')").query(Int::class.java).single() }

    private fun processingClaimedBy(server: String): Int =
        QUEUES.sumOf { jdbc.sql("SELECT count(*) FROM $it WHERE status = 'PROCESSING' AND claimed_by = :s").param("s", server).query(Int::class.java).single() }

    private fun rows(sql: String): List<Pair<String, Int>> = jdbc.sql(sql).query { rs, _ -> rs.getString(1) to rs.getInt(2) }.list()

    private fun StringBuilder.table(title: String, rows: List<Pair<String, Int>>) {
        appendLine("**$title**")
        appendLine()
        appendLine("| 항목 | 건수 |")
        appendLine("|---|---|")
        rows.forEach { (name, value) -> appendLine("| $name | $value |") }
        if (rows.isEmpty()) appendLine("| (없음) | 0 |")
        appendLine()
    }

    private fun secondsSince(startedAt: Long) = (System.nanoTime() - startedAt) / 1_000_000_000

    companion object {
        const val PAYMENTS = 8_000
        const val MEMBERS = 50
        val QUEUES = listOf("pg_callback_inbox", "side_effect")
        val METRIC_QUEUES = listOf("callback", "side_effect")

        private val postgres by lazy { PostgreSQLContainer(DockerImageName.parse(POSTGRES_IMAGE)).apply { start() } }
        private val jdbc by lazy { JdbcClient.create(DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)) }
    }
}
