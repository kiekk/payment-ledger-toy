package com.kiekk.ledger.api.reconciliation

import com.kiekk.ledger.api.IntegrationTestSupport
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.assertEquals

/** 완료 기준 7: 예약 작업이 전날 치를 돈다. 매초 돌게 해서 확인한다 */
@SpringBootTest(properties = ["ledger.reconciliation.enabled=true", "ledger.reconciliation.cron=* * * * * *"])
class ReconciliationScheduleTest : IntegrationTestSupport() {

    @Test
    fun `예약 작업이 벤더마다 전날 날짜로 대사를 돌리고 실행 기록을 남긴다`() {
        val deadline = System.currentTimeMillis() + 5_000
        var dates: List<LocalDate> = emptyList()
        while (dates.size < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(100)
            dates = jdbc.sql("SELECT target_date FROM reconciliation_run WHERE finished_at IS NOT NULL ORDER BY pg_vendor")
                .query(LocalDate::class.java).list().filterNotNull()
        }

        val yesterday = LocalDate.now(ZoneOffset.UTC).minusDays(1)
        assertEquals(listOf(yesterday, yesterday), dates)
    }
}
