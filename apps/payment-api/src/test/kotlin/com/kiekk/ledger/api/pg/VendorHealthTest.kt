package com.kiekk.ledger.api.pg

import com.kiekk.ledger.api.MutableClock
import org.junit.jupiter.api.Test
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 7단계: 벤더 건강 판정 (S-4, S-5, S-6, S-9, S-15, S-16) */
class VendorHealthTest {

    private val clock = MutableClock()
    private val transitions = mutableListOf<VendorTransition>()
    private val properties = VendorHealthProperties(
        window = Duration.ofSeconds(10),
        minCalls = 4,
        failureRateThreshold = 0.5,
        slowCallThreshold = Duration.ofSeconds(2),
        slowCallRateThreshold = 0.8,
        sustain = Duration.ofSeconds(5),
        openFor = Duration.ofSeconds(30),
        recoverySteps = listOf(0.1, 0.5),
        recoveryStepCalls = 2,
        recoveryStepHold = Duration.ZERO,
    )
    private val health = newHealth(properties)

    private fun newHealth(properties: VendorHealthProperties) =
        VendorHealth(listOf("A", "B"), properties, clock) { transitions += it }

    private fun VendorHealth.fail(vendor: String = "A", times: Int = 1) = repeat(times) { record(vendor, failed = true, elapsed = Duration.ZERO) }
    private fun VendorHealth.succeed(vendor: String = "A", times: Int = 1, elapsed: Duration = Duration.ZERO) =
        repeat(times) { record(vendor, failed = false, elapsed = elapsed) }

    private fun seconds(n: Long) = Duration.ofSeconds(n)

    /** 기준을 넘긴 채 지속 시간을 채워 차단시킨다 */
    private fun open(vendor: String = "A") {
        health.fail(vendor, 4)
        clock.advance(seconds(5))
        health.fail(vendor)
        assertEquals(VendorState.OPEN, health.state(vendor))
    }

    // ---- 완료 기준 2, 3

    @Test
    fun `실패율이 기준을 넘어도 지속 시간이 차기 전에는 차단하지 않는다`() {
        health.fail(times = 20)
        clock.advance(seconds(4))
        health.fail()

        assertEquals(VendorState.CLOSED, health.state("A"))
        assertEquals(1.0, health.weightFactor("A"))
        assertEquals(emptyList(), transitions)
    }

    @Test
    fun `실패율이 기준을 넘는 상태가 지속 시간만큼 이어지면 차단한다`() {
        health.fail(times = 4)
        clock.advance(seconds(5))
        health.fail()

        assertEquals(VendorState.OPEN, health.state("A"))
        assertFalse(health.allows("A"))
        assertEquals(0.0, health.weightFactor("A"))
        assertEquals(listOf(Triple("A", VendorState.CLOSED, VendorState.OPEN)), transitions.map { Triple(it.vendor, it.from, it.to) })
        assertTrue(transitions.single().reason.startsWith("실패율 1.00"), transitions.single().reason)
    }

    @Test
    fun `잠깐 실패가 몰렸다가 회복하면 차단하지 않고, 지속 시간을 처음부터 다시 잰다`() {
        health.fail(times = 4)
        clock.advance(seconds(3))
        // 성공이 쌓여 실패율이 기준 아래로 내려갔다.
        health.succeed(times = 5)
        clock.advance(seconds(2))
        // 다시 기준을 넘었다. 처음 넘은 때부터 5초가 지났지만 이어진 것이 아니다.
        health.fail(times = 2)

        assertEquals(VendorState.CLOSED, health.state("A"))

        // 이번에는 넘는 상태가 5초 동안 이어졌다.
        clock.advance(seconds(5))
        health.fail()
        assertEquals(VendorState.OPEN, health.state("A"))
    }

    @Test
    fun `호출이 최소 건수보다 적으면 모두 실패해도 판정하지 않는다`() {
        health.fail(times = 3)
        clock.advance(seconds(6))
        health.fail(times = 0)
        clock.advance(seconds(6))
        // 앞의 3건은 시간 창 밖으로 나갔다.
        health.fail(times = 3)

        assertEquals(VendorState.CLOSED, health.state("A"))
    }

    @Test
    fun `실패는 아니어도 느린 호출의 비율이 기준을 넘는 상태가 이어지면 차단한다`() {
        health.succeed(times = 4, elapsed = seconds(2))
        clock.advance(seconds(5))
        health.succeed(elapsed = seconds(3))

        assertEquals(VendorState.OPEN, health.state("A"))
    }

    @Test
    fun `느린 호출이 기준 비율보다 적으면 차단하지 않는다`() {
        health.succeed(times = 3, elapsed = seconds(2))
        health.succeed(times = 2)
        clock.advance(seconds(5))
        health.succeed()

        assertEquals(VendorState.CLOSED, health.state("A"))
    }

    @Test
    fun `지속 시간을 0 으로 두면 기준을 넘는 즉시 차단한다`() {
        val impatient = newHealth(properties.copy(sustain = Duration.ZERO))

        impatient.fail(times = 4)

        assertEquals(VendorState.OPEN, impatient.state("A"))
    }

    // ---- 완료 기준 5 (S-9)

    @Test
    fun `차단 뒤 대기 시간이 지나면 줄인 가중치로 확인하고, 성공이 쌓이면 단계적으로 되돌린다`() {
        open()
        clock.advance(seconds(29))
        assertEquals(VendorState.OPEN, health.state("A"))

        clock.advance(seconds(1))
        assertEquals(VendorState.HALF_OPEN, health.state("A"))
        assertTrue(health.allows("A"))
        assertEquals(0.1, health.weightFactor("A"))

        health.succeed()
        assertEquals(0.1, health.weightFactor("A"))
        health.succeed()
        assertEquals(0.5, health.weightFactor("A"))

        health.succeed(times = 2)
        assertEquals(VendorState.CLOSED, health.state("A"))
        assertEquals(1.0, health.weightFactor("A"))
        assertEquals(
            listOf(VendorState.CLOSED to VendorState.OPEN, VendorState.OPEN to VendorState.HALF_OPEN, VendorState.HALF_OPEN to VendorState.CLOSED),
            transitions.map { it.from to it.to },
        )
    }

    @Test
    fun `확인 호출이 실패하면 다시 차단하고 대기 시간을 처음부터 기다린다`() {
        open()
        clock.advance(seconds(30))
        health.succeed()
        health.fail()

        assertEquals(VendorState.OPEN, health.state("A"))
        clock.advance(seconds(29))
        assertEquals(VendorState.OPEN, health.state("A"))
        clock.advance(seconds(1))
        assertEquals(VendorState.HALF_OPEN, health.state("A"))
        // 앞 단계에서 쌓은 성공은 이어지지 않는다.
        health.succeed()
        assertEquals(0.1, health.weightFactor("A"))
    }

    @Test
    fun `차단 중에 끝난 호출은 판정에 넣지 않고, 복귀한 뒤에는 예전 실패를 기억하지 않는다`() {
        open()
        health.succeed(times = 10)
        assertEquals(VendorState.OPEN, health.state("A"))

        clock.advance(seconds(30))
        health.succeed(times = 4)
        assertEquals(VendorState.CLOSED, health.state("A"))
        // 복귀 직후의 실패 3건은 최소 건수에 못 미친다.
        health.fail(times = 3)
        clock.advance(seconds(5))
        assertEquals(VendorState.CLOSED, health.state("A"))
    }

    // ---- 7-2 완료 기준 6

    @Test
    fun `확인 단계마다 최소 시간을 머문다 - 성공이 몰려도 그 안에는 다음 단계로 가지 않는다`() {
        val held = newHealth(properties.copy(recoveryStepHold = seconds(5)))
        held.fail(times = 4)
        clock.advance(seconds(5))
        held.fail()
        clock.advance(seconds(30))
        assertEquals(VendorState.HALF_OPEN, held.state("A"))

        // 이 벤더를 기다리던 조회 100건이 한꺼번에 성공했다.
        held.succeed(times = 100)
        assertEquals(0.1, held.weightFactor("A"))

        clock.advance(seconds(5))
        held.succeed(times = 2)
        assertEquals(0.5, held.weightFactor("A"))
        held.succeed(times = 100)
        assertEquals(VendorState.HALF_OPEN, held.state("A"))

        clock.advance(seconds(5))
        held.succeed(times = 2)
        assertEquals(VendorState.CLOSED, held.state("A"))
    }

    @Test
    fun `확인 단계에서 실패 한 건으로는 다시 차단하지 않고 실패율로 판정한다`() {
        val held = newHealth(properties.copy(recoveryStepHold = seconds(5), recoveryStepCalls = 5))
        held.fail(times = 4)
        clock.advance(seconds(5))
        held.fail()
        clock.advance(seconds(30))

        // 밀린 조회 100건 가운데 4건이 실패했다. 평소에도 그만큼은 실패하는 벤더다.
        repeat(4) {
            held.succeed(times = 24)
            held.fail()
        }
        assertEquals(VendorState.HALF_OPEN, held.state("A"))

        clock.advance(seconds(5))
        held.succeed(times = 5)
        assertEquals(0.5, held.weightFactor("A"))
    }

    @Test
    fun `확인 단계에서 성공이 많이 쌓인 뒤에도 실패가 이어지면 한 묶음 만에 다시 차단한다`() {
        val held = newHealth(properties.copy(recoveryStepHold = seconds(5), recoveryStepCalls = 5))
        held.fail(times = 4)
        clock.advance(seconds(5))
        held.fail()
        clock.advance(seconds(30))

        held.succeed(times = 100)
        held.fail(times = 5)

        assertEquals(VendorState.OPEN, held.state("A"))
    }

    @Test
    fun `확인 단계에서 실패율이 기준을 넘으면 유지 시간을 기다리지 않고 다시 차단한다`() {
        val held = newHealth(properties.copy(recoveryStepHold = seconds(5)))
        held.fail(times = 4)
        clock.advance(seconds(5))
        held.fail()
        clock.advance(seconds(30))

        // 한 건만 보고는 판정하지 않는다. 최소 건수(2)를 채운 뒤에 본다.
        held.fail()
        assertEquals(VendorState.HALF_OPEN, held.state("A"))
        held.fail()

        assertEquals(VendorState.OPEN, held.state("A"))
    }

    // ---- 완료 기준 10 (S-15)

    @Test
    fun `벤더마다 따로 판정한다`() {
        open("A")

        assertEquals(VendorState.CLOSED, health.state("B"))
        assertTrue(health.allows("B"))
    }

    @Test
    fun `판정기 둘은 서로의 판정을 모른다`() {
        val other = newHealth(properties)

        open("A")

        assertEquals(VendorState.OPEN, health.state("A"))
        assertEquals(VendorState.CLOSED, other.state("A"))
    }
}
