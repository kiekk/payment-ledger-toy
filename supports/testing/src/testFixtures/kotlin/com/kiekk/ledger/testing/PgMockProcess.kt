package com.kiekk.ledger.testing

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.io.File
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * pg-mock 의 실행 파일(jar)을 별도 프로세스로 띄운다. 자기 PostgreSQL 컨테이너를 따로 갖는다.
 * 테스트 JVM 하나에 벤더마다 하나씩만 띄워 같이 쓰고, JVM 이 끝날 때 내린다.
 *
 * jar 경로는 시스템 프로퍼티 `pgmock.jar` 로 받는다. pg-mock 의 코드나 타입은 참조하지 않는다.
 */
class PgMockProcess private constructor(
    val baseUrl: String,
    private val process: Process,
    private val jdbc: JdbcClient,
) {
    private val http = HttpClient.newHttpClient()

    /**
     * pg-mock 이 보내기로 한 콜백이 모두 나갈 때까지 기다린다.
     * 콜백은 응답과 따로 나가므로, 기다리지 않으면 앞 테스트의 콜백이 다음 테스트에 섞인다.
     */
    fun awaitCallbacksDelivered(timeout: Duration = Duration.ofSeconds(10)) {
        val request = HttpRequest.newBuilder(URI.create("$baseUrl/pg/admin/callbacks/pending")).GET().build()
        val deadline = System.currentTimeMillis() + timeout.toMillis()
        while (System.currentTimeMillis() < deadline) {
            val body = http.send(request, HttpResponse.BodyHandlers.ofString()).body()
            if (body.replace(" ", "") == "{\"pending\":0}") return
            Thread.sleep(20)
        }
        error("pg-mock 의 콜백 전송이 ${timeout.toSeconds()}초 안에 끝나지 않았다")
    }

    /** 장애 설정과 장부를 처음 상태로 되돌린다 */
    fun reset() {
        awaitCallbacksDelivered()
        val response = http.send(
            HttpRequest.newBuilder(URI.create("$baseUrl/pg/admin/faults")).DELETE().build(),
            HttpResponse.BodyHandlers.discarding(),
        )
        check(response.statusCode() == 204) { "pg-mock 초기화 실패: ${response.statusCode()}" }
        DatabaseCleaner.truncateAll(jdbc)
    }

    val isAlive: Boolean get() = process.isAlive

    companion object {
        /** 처음 부를 때 띄운다 */
        val shared: PgMockProcess by lazy { start(vendor = "A") }

        /** 두 번째 벤더. 장부와 장애 설정이 A 와 따로다 */
        val sharedB: PgMockProcess by lazy { start(vendor = "B") }

        private fun start(vendor: String): PgMockProcess {
            val jar = File(checkNotNull(System.getProperty("pgmock.jar")) { "시스템 프로퍼티 pgmock.jar 가 없다" })
            check(jar.isFile) { "pg-mock 실행 파일이 없다: $jar (./gradlew :apps:pg-mock:bootJar)" }

            val postgres = PostgreSQLContainer(DockerImageName.parse(POSTGRES_IMAGE)).apply { start() }
            val port = ServerSocket(0).use { it.localPort }
            val log = File("build/pg-mock-$vendor.log").apply { parentFile.mkdirs() }

            val process = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/java").path,
                "-jar", jar.path,
                "--server.port=$port",
                "--pgmock.vendor=$vendor",
                // TIMEOUT 장애에서 응답을 붙잡는 시간. 테스트의 PG 응답 타임아웃(500ms)보다 길다.
                "--pgmock.timeout-hold=1500ms",
                "--spring.datasource.url=${postgres.jdbcUrl}",
                "--spring.datasource.username=${postgres.username}",
                "--spring.datasource.password=${postgres.password}",
            ).redirectErrorStream(true).redirectOutput(log).start()
            Runtime.getRuntime().addShutdownHook(Thread { process.destroyForcibly() })

            val baseUrl = "http://localhost:$port"
            awaitHealthy(baseUrl, process, log)

            val dataSource = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
            return PgMockProcess(baseUrl, process, JdbcClient.create(dataSource))
        }

        private fun awaitHealthy(baseUrl: String, process: Process, log: File) {
            val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build()
            val request = HttpRequest.newBuilder(URI.create("$baseUrl/actuator/health")).GET().build()
            val deadline = System.currentTimeMillis() + 60_000
            while (System.currentTimeMillis() < deadline) {
                check(process.isAlive) { "pg-mock 이 시작하다 죽었다. 로그: ${log.absolutePath}" }
                val up = runCatching { http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode() == 200 }
                    .getOrDefault(false)
                if (up) return
                Thread.sleep(200)
            }
            process.destroyForcibly()
            error("pg-mock 이 60초 안에 뜨지 않았다. 로그: ${log.absolutePath}")
        }
    }
}
