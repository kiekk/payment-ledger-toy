package com.kiekk.ledger.testing

import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * [block] 을 [times] 번, 가능한 한 같은 순간에 시작시킨다.
 * 각 실행의 결과나 예외를 호출 순서대로 돌려준다.
 */
fun <T> runConcurrently(times: Int, timeoutSeconds: Long = 30, block: (index: Int) -> T): List<Result<T>> {
    val ready = CountDownLatch(times)
    val start = CountDownLatch(1)
    val pool = Executors.newFixedThreadPool(times)
    try {
        val futures = (0 until times).map { index ->
            pool.submit(
                Callable {
                    ready.countDown()
                    start.await()
                    runCatching { block(index) }
                },
            )
        }
        check(ready.await(timeoutSeconds, TimeUnit.SECONDS)) { "스레드가 준비되지 않았다" }
        start.countDown()
        return futures.map { it.get(timeoutSeconds, TimeUnit.SECONDS) }
    } finally {
        pool.shutdownNow()
    }
}
