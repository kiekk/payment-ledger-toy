package com.kiekk.ledger.api.queue

import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 큐를 비우는 스레드들. 콜백 워커와 부수효과 워커가 같이 쓴다.
 * [drain] 은 선점할 행이 없을 때까지 선점해 처리하고 완료한 수를 돌려준다.
 * 주기 작업 스레드에서 직접 비우지 않는다. 밀린 행을 비우는 동안 복구 같은 다른 주기 작업이 밀리기 때문이다.
 */
class QueueDrainers(
    name: String,
    private val concurrency: Int,
    private val drain: () -> Int,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val pool = Executors.newFixedThreadPool(concurrency) { Thread(it, name).apply { isDaemon = true } }
    private val running = AtomicInteger()
    private val requested = AtomicBoolean()

    /** 쉬고 있는 스레드를 모두 깨운다. 기다리지 않고 돌아온다 */
    fun wake() {
        // 모두 도는 중이면 표시만 남긴다. 선점할 행이 없다고 보고 내려가던 스레드가 이 표시를 보고 다시 돈다.
        requested.set(true)
        while (true) {
            val current = running.get()
            if (current >= concurrency) return
            if (!running.compareAndSet(current, current + 1)) continue
            pool.execute {
                try {
                    requested.set(false)
                    runCatching { drain() }.onFailure { log.warn("큐 처리 실패 : {}", it.toString()) }
                } finally {
                    running.decrementAndGet()
                    if (requested.get()) wake()
                }
            }
        }
    }

    /** 스레드마다 [drain] 을 한 번씩 돌리고 모두 끝나기를 기다린다. 완료한 수의 합을 돌려준다 */
    fun drainAndWait(): Int = List(concurrency) { pool.submit<Int> { drain() } }.sumOf { it.get() }

    /** 하던 건을 끝낼 때까지 [wait] 만큼 기다린다 */
    fun shutdown(wait: Duration) {
        pool.shutdown()
        pool.awaitTermination(wait.toMillis(), TimeUnit.MILLISECONDS)
    }
}
