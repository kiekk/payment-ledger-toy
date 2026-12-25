package com.kiekk.ledger.api.pg

import com.kiekk.ledger.api.ServerInstance
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Clock
import java.time.Duration
import java.util.Random

data class VendorProperties(
    val name: String,
    val baseUrl: String,
    /** 새 결제를 나눠 보내는 비율. 0 이면 평소에는 받지 않고, 다른 벤더가 모두 차단일 때만 받는다 */
    val weight: Int = 1,
)

data class VendorHealthProperties(
    /** 이 시간 안의 호출만 보고 판정한다 */
    val window: Duration = Duration.ofSeconds(10),
    /** 시간 창 안의 호출이 이보다 적으면 판정하지 않는다 */
    val minCalls: Int = 10,
    val failureRateThreshold: Double = 0.5,
    val slowCallThreshold: Duration = Duration.ofSeconds(2),
    val slowCallRateThreshold: Double = 0.8,
    /** 기준을 넘는 상태가 이만큼 이어져야 차단한다. 0 이면 넘는 즉시 차단한다 */
    val sustain: Duration = Duration.ofSeconds(5),
    /** 차단한 뒤 이만큼 지나면 일부 요청으로 확인한다 */
    val openFor: Duration = Duration.ofSeconds(30),
    /** 확인하는 동안 가중치에 곱하는 비율. 단계마다 [recoveryStepCalls] 건 이상을 보고, 실패율이 기준 아래면 다음 단계로 간다 */
    val recoverySteps: List<Double> = listOf(0.1, 0.5),
    val recoveryStepCalls: Int = 5,
    /** 단계마다 적어도 이만큼 머문다. 밀려 있던 조회가 한꺼번에 몰려와도 그 안에는 다음 단계로 가지 않는다 */
    val recoveryStepHold: Duration = Duration.ofSeconds(5),
)

/** 벤더 장애로 결과를 모르는 결제가 있는 주문에 새 결제 요청이 왔을 때 */
enum class PendingPolicy {
    /** 그 결제가 확정될 때까지 새 결제를 만들지 않는다. 회원은 벤더가 돌아올 때까지 기다린다 */
    WAIT,

    /** 그 결제를 실패로 확정하고 다른 벤더로 새 결제를 만든다. 원래 벤더가 승인해 둔 경우 이중 승인이 생겼다가 취소된다 */
    RETRY_OTHER_VENDOR,
}

@ConfigurationProperties("ledger.pg")
data class PgProperties(
    val vendors: List<VendorProperties>,
    val connectTimeout: Duration = Duration.ofSeconds(1),
    val readTimeout: Duration = Duration.ofSeconds(3),
    val health: VendorHealthProperties = VendorHealthProperties(),
    val pendingPolicy: PendingPolicy = PendingPolicy.WAIT,
    /** 워커와 복구가 벤더 하나를 부르는 초당 횟수의 한도. 서버마다 따로 센다. 0 이하면 제한하지 않는다 */
    val backgroundRateLimit: Int = 100,
) {
    init {
        require(vendors.isNotEmpty()) { "ledger.pg.vendors 에 벤더가 하나 이상 있어야 한다" }
        require(vendors.map { it.name }.distinct().size == vendors.size) { "벤더 이름이 겹친다" }
    }
}

/** 벤더 이름으로 그 벤더의 클라이언트를 찾는다. 결제를 맡은 벤더로만 부르기 위해 쓴다 */
class PgClients(clients: List<HttpPgClient>) {
    private val byVendor = clients.associateBy { it.vendor }

    val all: List<HttpPgClient> = clients
    val vendors: List<String> = clients.map { it.vendor }

    fun find(vendor: String): HttpPgClient? = byVendor[vendor]

    fun get(vendor: String): HttpPgClient = checkNotNull(byVendor[vendor]) { "설정에 없는 벤더다: $vendor" }
}

@Configuration(proxyBeanMethods = false)
class PgConfig {
    private val log = LoggerFactory.getLogger(javaClass)

    @Bean
    fun clock(): Clock = Clock.systemUTC()

    @Bean
    fun pgClients(properties: PgProperties) = PgClients(
        properties.vendors.map { HttpPgClient(it.name, it.baseUrl, properties.connectTimeout, properties.readTimeout) },
    )

    @Bean
    fun vendorHealth(properties: PgProperties, clock: Clock, jdbc: JdbcClient, server: ServerInstance): VendorHealth {
        val instance = server.id
        return VendorHealth(properties.vendors.map { it.name }, properties.health, clock) { transition ->
            log.warn("벤더 상태 변경 {} : {} -> {} ({})", transition.vendor, transition.from, transition.to, transition.reason)
            // 기록에 실패해도 결제 흐름을 막지 않는다.
            runCatching {
                jdbc.sql(
                    """
                    INSERT INTO vendor_health_event (pg_vendor, instance, from_state, to_state, reason)
                    VALUES (:vendor, :instance, :from, :to, :reason)
                    """.trimIndent(),
                )
                    .param("vendor", transition.vendor).param("instance", instance)
                    .param("from", transition.from.name).param("to", transition.to.name)
                    .param("reason", transition.reason.take(200))
                    .update()
            }.onFailure { log.error("벤더 상태 변경 기록 실패 : {}", it.toString()) }
        }
    }

    @Bean
    fun vendorRouter(properties: PgProperties, health: VendorHealth) = VendorRouter(properties.vendors, health, Random())
}
