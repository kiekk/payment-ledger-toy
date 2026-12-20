package com.kiekk.ledger.api.pg

import com.kiekk.ledger.testing.PgMockProcess
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.web.client.RestClient
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * 측정: 벤더가 일부 비율만 실패할 때(E-13) 지속 시간 조건이 차단·복귀 횟수에 주는 영향.
 *
 * 실제 시계와 실제 pg-mock 으로 15초씩 초당 50건쯤 조회를 보낸다. 판정 기준은 실행 시간을 줄이려고 작게 잡았다
 * (시간 창 2초, 실패율 0.5, 대기 2초). 숫자는 기계와 실행마다 조금씩 다르다.
 * 빌드에서는 빠진다: ./gradlew :apps:payment-api:benchmark --tests '*VendorSustain*'
 */
@Tag("benchmark")
class VendorSustainBenchmark {

    private val pgMock = PgMockProcess.shared
    private val admin = RestClient.create(pgMock.baseUrl)
    private val client = HttpPgClient("A", pgMock.baseUrl, Duration.ofMillis(500), Duration.ofMillis(500))

    @Test
    fun `부분 장애에서 지속 시간 조건이 있을 때와 없을 때의 전환 횟수를 잰다`() {
        val lines = listOf(0.3, 0.45, 0.6).flatMap { ratio -> listOf(Duration.ZERO, Duration.ofSeconds(2)).map { run(ratio, it) } }

        lines.forEach { println("VENDOR-SUSTAIN $it") }
        File("build/reports/benchmark").mkdirs()
        File("build/reports/benchmark/vendor-sustain.md").writeText(lines.joinToString("\n", postfix = "\n"))
    }

    private fun run(failureRatio: Double, sustain: Duration): String {
        pgMock.reset()
        admin.put().uri("/pg/admin/outage").contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("startsAt" to Instant.now().minusSeconds(1).toString(), "endsAt" to Instant.now().plusSeconds(120).toString(), "affectedRatio" to failureRatio, "fault" to "SERVER_ERROR"))
            .retrieve().toBodilessEntity()

        val transitions = mutableListOf<VendorTransition>()
        val health = VendorHealth(
            listOf("A"),
            VendorHealthProperties(
                window = Duration.ofSeconds(2), minCalls = 10, failureRateThreshold = 0.5, sustain = sustain,
                openFor = Duration.ofSeconds(2), recoverySteps = listOf(0.5), recoveryStepCalls = 3, recoveryStepHold = Duration.ofSeconds(1),
            ),
            Clock.systemUTC(),
        ) { transitions += it }

        var calls = 0
        var failed = 0
        var blockedTicks = 0
        var ticks = 0
        val end = System.nanoTime() + Duration.ofSeconds(15).toNanos()
        while (System.nanoTime() < end) {
            ticks++
            if (health.allows("A")) {
                val startedAt = System.nanoTime()
                val unknown = client.query(ticks.toLong()) is PgQueryResult.Unknown
                health.record("A", failed = unknown, elapsed = Duration.ofNanos(System.nanoTime() - startedAt))
                calls++
                if (unknown) failed++
            } else {
                blockedTicks++
            }
            Thread.sleep(20)
        }
        admin.delete().uri("/pg/admin/outage").retrieve().toBodilessEntity()

        val opened = transitions.count { it.to == VendorState.OPEN }
        return "| $failureRatio | ${sustain.toSeconds()}s | $opened | ${transitions.size} | ${blockedTicks * 100 / ticks}% | $calls | $failed |"
    }
}
