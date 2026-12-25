package com.kiekk.ledger.api.pg

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 워커와 복구가 PG 를 부르는 속도를 벤더별로 제한한다. 서버마다 따로 세고 서로 공유하지 않는다.
 * 호출을 1/[perSecond] 초 간격으로 줄 세운다. 차례가 아니면 차례가 올 때까지 기다린다.
 * 밀린 행을 한꺼번에 비울 때 PG 로 가는 호출이 몰리지 않게 하려는 것이다. 회원 요청은 여기를 거치지 않는다.
 */
class BackgroundRateLimiter(
    /** 0 이하면 제한하지 않는다 */
    private val perSecond: Int,
    private val nanoTime: () -> Long = System::nanoTime,
    private val sleepNanos: (Long) -> Unit = { Thread.sleep(it / 1_000_000, (it % 1_000_000).toInt()) },
) {
    private val nextSlot = ConcurrentHashMap<String, AtomicLong>()

    /** 이 벤더를 부를 차례가 올 때까지 기다린다. 기다린 시간(나노초)을 돌려준다 */
    fun acquire(vendor: String): Long {
        if (perSecond <= 0) return 0
        val interval = 1_000_000_000L / perSecond
        val now = nanoTime()
        // 내 차례는 지금과 앞사람의 다음 차례 중 늦은 쪽이다.
        val next = nextSlot.computeIfAbsent(vendor) { AtomicLong(now) }.getAndUpdate { maxOf(it, now) + interval }
        val wait = maxOf(next, now) - now
        if (wait > 0) sleepNanos(wait)
        return wait
    }
}
