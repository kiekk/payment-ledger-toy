package com.kiekk.ledger.api

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicReference

/** 멈춰 있는 시계. [advance] 로만 움직인다. 지속 시간과 대기 시간을 sleep 없이 시험하려고 쓴다 */
class MutableClock(start: Instant = Instant.parse("2026-01-01T00:00:00Z")) : Clock() {
    private val now = AtomicReference(start)

    fun advance(duration: Duration) {
        now.updateAndGet { it + duration }
    }

    override fun instant(): Instant = now.get()
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId): Clock = this
}

@TestConfiguration(proxyBeanMethods = false)
class TestClockConfiguration {
    @Bean
    @Primary
    fun testClock() = MutableClock()
}
