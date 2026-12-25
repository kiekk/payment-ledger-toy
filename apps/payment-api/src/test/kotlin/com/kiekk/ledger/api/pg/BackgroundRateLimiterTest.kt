package com.kiekk.ledger.api.pg

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** S-17: 워커와 복구의 PG 호출을 벤더별로 일정한 간격으로 줄 세운다 */
class BackgroundRateLimiterTest {

    private var now = 0L
    private val slept = mutableListOf<Long>()

    /** 기다리면 시계가 그만큼 간다 */
    private fun limiter(perSecond: Int) = BackgroundRateLimiter(perSecond, nanoTime = { now }, sleepNanos = { slept += it; now += it })

    @Test
    fun `초당 10번이면 몰려온 호출을 100ms 간격으로 내보낸다`() {
        val limiter = limiter(10)

        val waits = List(4) { limiter.acquire("A") }

        assertEquals(listOf(0L, 100_000_000L, 100_000_000L, 100_000_000L), waits)
    }

    @Test
    fun `간격보다 뜸하게 오는 호출은 기다리지 않는다`() {
        val limiter = limiter(10)

        val waits = List(3) { limiter.acquire("A").also { now += 150_000_000 } }

        assertEquals(listOf(0L, 0L, 0L), waits)
    }

    @Test
    fun `벤더마다 따로 센다`() {
        val limiter = limiter(10)

        assertEquals(listOf(0L, 0L), listOf(limiter.acquire("A"), limiter.acquire("B")))
    }

    @Test
    fun `한도가 0 이면 기다리지 않는다`() {
        val limiter = limiter(0)

        assertEquals(listOf(0L, 0L, 0L), List(3) { limiter.acquire("A") })
        assertEquals(emptyList(), slept)
    }
}
