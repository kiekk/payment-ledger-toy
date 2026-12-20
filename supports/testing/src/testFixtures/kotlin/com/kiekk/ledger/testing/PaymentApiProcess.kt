package com.kiekk.ledger.testing

import java.io.File
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * 결제 서버의 실행 파일(jar)을 별도 프로세스로 띄운다. 서버 여러 대와 강제 종료를 시험할 때 쓴다.
 * jar 경로는 시스템 프로퍼티 `paymentapi.jar` 로 받는다.
 */
class PaymentApiProcess(
    val name: String,
    private val args: List<String>,
) {
    val port: Int = ServerSocket(0).use { it.localPort }
    val baseUrl = "http://localhost:$port"
    private val log = File("build/payment-api-$name.log").apply { parentFile.mkdirs() }
    private var process: Process? = null

    val isAlive: Boolean get() = process?.isAlive == true

    fun start() {
        val jar = File(checkNotNull(System.getProperty("paymentapi.jar")) { "시스템 프로퍼티 paymentapi.jar 가 없다" })
        check(jar.isFile) { "결제 서버 실행 파일이 없다: $jar (./gradlew :apps:payment-api:bootJar)" }

        val started = ProcessBuilder(
            listOf(File(System.getProperty("java.home"), "bin/java").path, "-jar", jar.path, "--server.port=$port", "--ledger.instance-id=$name") + args,
        ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log)).start()
        process = started
        Runtime.getRuntime().addShutdownHook(Thread { started.destroyForcibly() })

        val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build()
        val request = HttpRequest.newBuilder(URI.create("$baseUrl/actuator/health")).GET().build()
        val deadline = System.currentTimeMillis() + 60_000
        while (System.currentTimeMillis() < deadline) {
            check(started.isAlive) { "결제 서버 $name 이 시작하다 죽었다. 로그: ${log.absolutePath}" }
            if (runCatching { http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode() == 200 }.getOrDefault(false)) return
            Thread.sleep(200)
        }
        error("결제 서버 $name 이 60초 안에 뜨지 않았다. 로그: ${log.absolutePath}")
    }

    /** SIGKILL. 정리할 기회를 주지 않는다 */
    fun kill() {
        process?.destroyForcibly()?.waitFor()
    }

    /** SIGTERM. 내려갈 때까지 걸린 시간을 돌려준다. [timeout] 안에 못 내려가면 null 이다 */
    fun terminate(timeout: Duration = Duration.ofSeconds(60)): Duration? {
        val running = process ?: return Duration.ZERO
        val startedAt = System.nanoTime()
        running.destroy()
        if (!running.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) return null
        return Duration.ofNanos(System.nanoTime() - startedAt)
    }
}
