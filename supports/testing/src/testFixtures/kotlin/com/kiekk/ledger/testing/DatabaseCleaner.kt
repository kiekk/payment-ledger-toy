package com.kiekk.ledger.testing

import org.springframework.jdbc.core.simple.JdbcClient

object DatabaseCleaner {

    /** public 스키마의 모든 테이블을 비운다. 마이그레이션 이력은 남긴다. */
    fun truncateAll(jdbc: JdbcClient) {
        val tables = jdbc.sql(
            """
            SELECT tablename FROM pg_tables
            WHERE schemaname = 'public' AND tablename <> 'flyway_schema_history'
            """.trimIndent(),
        ).query(String::class.java).list()
        if (tables.isEmpty()) return

        jdbc.sql("TRUNCATE ${tables.joinToString { "\"$it\"" }} RESTART IDENTITY CASCADE").update()
    }
}
