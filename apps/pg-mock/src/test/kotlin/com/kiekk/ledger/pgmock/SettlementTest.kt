package com.kiekk.ledger.pgmock

import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.assertEquals

/** 완료 기준 6: 일별 정산과 정산 불일치 주입 (E-11) */
class SettlementTest : PgMockTestSupport() {

    private val today: LocalDate get() = LocalDate.now(ZoneOffset.UTC)

    private fun settlement(date: LocalDate = today): JsonNode =
        client.get().uri("/pg/v1/settlements?date={date}", date.toString()).retrieve().body(JsonNode::class.java)!!

    private fun JsonNode.rowsAsPairs(): List<Pair<String, String>> =
        this["rows"].toList().map { it["transactionKey"].asString() to it["type"].asString() }

    @Test
    fun `그날 승인된 건과 취소된 건이 정산에 나온다`() {
        val kept = approve(newPaymentId(), amount = 1_000)["transactionKey"].asString()
        val canceled = approve(newPaymentId(), amount = 2_000)["transactionKey"].asString()
        cancel(canceled)

        val result = settlement()

        assertEquals("A", result["vendor"].asString())
        assertEquals(
            setOf(kept to "APPROVED", canceled to "APPROVED", canceled to "CANCELED"),
            result.rowsAsPairs().toSet(),
        )
    }

    @Test
    fun `거절된 건과 다른 날의 건은 정산에 나오지 않는다`() {
        val declined = newPaymentId()
        putScenario(declined, step("APPROVE", responseFault = "DECLINE_LIMIT"))
        approve(declined)
        approve(newPaymentId())

        assertEquals(1, settlement()["rows"].size())
        assertEquals(0, settlement(today.minusDays(1))["rows"].size())
    }

    @Test
    fun `E-11 정산 불일치 - 금액이 다른 건`() {
        val key = approve(newPaymentId(), amount = 1_000)["transactionKey"].asString()
        putAdmin("settlement-tamper", mapOf("amountOverrides" to mapOf(key to 900)))

        assertEquals(900, settlement()["rows"].single()["amount"].asLong())
        // 장부는 그대로다.
        assertEquals(1_000, ledger()["approvedAmount"].asLong())
    }

    @Test
    fun `E-11 정산 불일치 - 정산에서 빠진 건`() {
        val omitted = approve(newPaymentId())["transactionKey"].asString()
        val kept = approve(newPaymentId())["transactionKey"].asString()
        putAdmin("settlement-tamper", mapOf("omittedTransactionKeys" to listOf(omitted)))

        assertEquals(listOf(kept to "APPROVED"), settlement().rowsAsPairs())
    }

    @Test
    fun `E-11 정산 불일치 - 정산에만 있는 건`() {
        approve(newPaymentId())
        putAdmin(
            "settlement-tamper",
            mapOf(
                "extraRows" to listOf(
                    mapOf(
                        "transactionKey" to "A-ghost",
                        "merchantPaymentId" to "pay-ghost",
                        "merchantOrderId" to "order-ghost",
                        "amount" to 5_000,
                        "type" to "APPROVED",
                        "occurredAt" to "2026-01-01T00:00:00Z",
                    ),
                ),
            ),
        )

        val rows = settlement()["rows"]

        assertEquals(2, rows.size())
        assertEquals("A-ghost", rows.last()["transactionKey"].asString())
        assertEquals(1, transactionCount())
    }
}
