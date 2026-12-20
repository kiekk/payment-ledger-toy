package com.kiekk.ledger.api.pg

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Duration

@ConfigurationProperties("ledger.pg")
data class PgProperties(
    val vendor: String = "A",
    val baseUrl: String = "http://localhost:8090",
    val connectTimeout: Duration = Duration.ofSeconds(1),
    val readTimeout: Duration = Duration.ofSeconds(3),
)

@Configuration(proxyBeanMethods = false)
class PgConfig {

    @Bean
    fun pgClient(properties: PgProperties) = HttpPgClient(
        vendor = properties.vendor,
        baseUrl = properties.baseUrl,
        connectTimeout = properties.connectTimeout,
        readTimeout = properties.readTimeout,
    )
}
