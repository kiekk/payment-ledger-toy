package com.kiekk.ledger.pgmock

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.boot.runApplication

@SpringBootApplication
@ConfigurationPropertiesScan
class PgMockApplication

fun main(args: Array<String>) {
    runApplication<PgMockApplication>(*args)
}
