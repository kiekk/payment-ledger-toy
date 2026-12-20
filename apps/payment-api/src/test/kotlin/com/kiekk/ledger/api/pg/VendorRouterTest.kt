package com.kiekk.ledger.api.pg

import com.kiekk.ledger.api.MutableClock
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.Random
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 7단계: 가중 라우팅 (S-1, S-2, S-7, S-8, S-9) */
class VendorRouterTest {

    private val clock = MutableClock()
    private val health = VendorHealth(
        listOf("A", "B"),
        VendorHealthProperties(minCalls = 4, sustain = Duration.ofSeconds(5), openFor = Duration.ofSeconds(30), recoverySteps = listOf(0.1)),
        clock,
    )

    private fun router(weightA: Int, weightB: Int) = VendorRouter(
        listOf(VendorProperties("A", "http://a", weightA), VendorProperties("B", "http://b", weightB)),
        health,
        // 시드를 고정해서 결과가 항상 같다.
        Random(42),
    )

    private fun open(vendor: String) {
        repeat(4) { health.record(vendor, failed = true, elapsed = Duration.ZERO) }
        clock.advance(Duration.ofSeconds(5))
        health.record(vendor, failed = true, elapsed = Duration.ZERO)
    }

    private fun shareOfA(router: VendorRouter): Int = (1..10_000).count { router.pick() == "A" }

    @Test
    fun `새 결제를 가중치 비율대로 나눈다`() {
        val a = shareOfA(router(90, 10))

        assertTrue(a in 8_800..9_200, "A=$a")
    }

    @Test
    fun `차단된 벤더는 후보에서 빠진다`() {
        open("A")

        assertEquals(0, shareOfA(router(90, 10)))
    }

    @Test
    fun `모든 벤더가 차단이면 고를 벤더가 없다`() {
        open("A")
        open("B")

        assertNull(router(90, 10).pick())
    }

    @Test
    fun `확인 중인 벤더는 줄인 가중치만큼만 받는다`() {
        open("A")
        clock.advance(Duration.ofSeconds(30))

        // A 는 90 x 0.1 = 9, B 는 10. A 의 몫은 9/19 = 47%
        val a = shareOfA(router(90, 10))

        assertEquals(VendorState.HALF_OPEN, health.state("A"))
        assertTrue(a in 4_400..5_100, "A=$a")
    }

    @Test
    fun `가중치 0 인 벤더는 평소에는 받지 않고 다른 벤더가 모두 차단일 때만 받는다`() {
        val router = router(100, 0)
        assertEquals(10_000, shareOfA(router))

        open("A")

        assertEquals("B", router.pick())
        assertEquals(
            listOf(VendorStatus("A", VendorState.OPEN, 100, 0.0), VendorStatus("B", VendorState.CLOSED, 0, 0.0)),
            router.status(),
        )
    }
}
