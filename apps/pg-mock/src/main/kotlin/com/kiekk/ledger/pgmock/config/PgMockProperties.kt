package com.kiekk.ledger.pgmock.config

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

@ConfigurationProperties("pgmock")
data class PgMockProperties(
    val vendor: String = "A",
    val idempotencyTtl: Duration = Duration.ofHours(24),
    val timeoutHold: Duration = Duration.ofSeconds(10),
)
