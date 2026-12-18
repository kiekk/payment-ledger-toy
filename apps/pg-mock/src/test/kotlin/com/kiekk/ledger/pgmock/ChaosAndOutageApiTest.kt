package com.kiekk.ledger.pgmock

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.web.client.HttpServerErrorException
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 완료 기준 4, 8: 확률 모드와 벤더 장애 구간을 API 로 설정한다 */
class ChaosAndOutageApiTest : PgMockTestSupport() {

    private fun outcomes(paymentIds: List<String>): List<String> = paymentIds.map { id ->
        runCatching { approve(id, callbackUrl = null, using = patientClient)["status"].asString() }
            .getOrElse { if (it is HttpServerErrorException) "ERROR" else throw it }
    }

    @Test
    fun `확률 모드 - 같은 시드로 다시 돌리면 결제마다 같은 결과가 나온다`() {
        val chaos = mapOf("seed" to 7, "probabilities" to mapOf("DECLINE_LIMIT" to 0.3, "SERVER_ERROR" to 0.3))
        val paymentIds = (1..60).map { "pay-fixed-$it" }

        putAdmin("chaos", chaos)
        val first = outcomes(paymentIds)
        // 호출 순번까지 같게 하려고 장애 설정과 장부를 처음 상태로 되돌린다.
        setUpSupport()
        putAdmin("chaos", chaos)
        val second = outcomes(paymentIds)

        assertEquals(first, second)
        assertTrue(first.toSet().containsAll(setOf("APPROVED", "DECLINED", "ERROR")), first.toSet().toString())
    }

    @Test
    fun `확률 모드 - 각본이 있는 결제는 각본을 따른다`() {
        putAdmin("chaos", mapOf("seed" to 7, "probabilities" to mapOf("SERVER_ERROR" to 1.0)))
        val scripted = newPaymentId()
        putScenario(scripted, step("APPROVE"))

        assertEquals("APPROVED", approve(scripted)["status"].asString())
        assertThrows<HttpServerErrorException> { approve(newPaymentId()) }
    }

    @Test
    fun `E-12 벤더 전체 장애 - 구간 안의 모든 요청이 실패하고 처리되지 않는다`() {
        putAdmin(
            "outage",
            mapOf(
                "startsAt" to Instant.now().minusSeconds(1).toString(),
                "endsAt" to Instant.now().plusSeconds(60).toString(),
                "affectedRatio" to 1.0,
                "fault" to "SERVER_ERROR",
            ),
        )

        repeat(20) { assertThrows<HttpServerErrorException> { approve(newPaymentId()) } }

        assertEquals(0, transactionCount())
    }

    @Test
    fun `E-12 벤더 전체 장애 - 각본보다 먼저 적용되고 구간이 끝나면 정상으로 돌아온다`() {
        val paymentId = newPaymentId()
        putScenario(paymentId, step("APPROVE"))
        putAdmin(
            "outage",
            mapOf(
                "startsAt" to Instant.now().minusSeconds(1).toString(),
                "endsAt" to Instant.now().plusMillis(700).toString(),
                "fault" to "SERVER_ERROR",
            ),
        )

        assertThrows<HttpServerErrorException> { approve(paymentId) }
        Thread.sleep(900)

        assertEquals("APPROVED", approve(paymentId)["status"].asString())
    }

    @Test
    fun `E-13 벤더 부분 장애 - 지정한 비율만 실패한다`() {
        putAdmin(
            "outage",
            mapOf(
                "startsAt" to Instant.now().minusSeconds(1).toString(),
                "endsAt" to Instant.now().plusSeconds(60).toString(),
                "affectedRatio" to 0.5,
                "fault" to "SERVER_ERROR",
            ),
        )

        val results = outcomes((1..200).map { "pay-partial-$it" })

        val failed = results.count { it == "ERROR" }
        assertTrue(failed in 70..130, "failed=$failed")
        // 실패한 요청은 처리되지 않았다.
        assertEquals((200 - failed).toLong(), transactionCount())
    }

    @Test
    fun `E-13 벤더 부분 장애 - 느려지기만 하는 구간`() {
        putAdmin(
            "outage",
            mapOf(
                "startsAt" to Instant.now().minusSeconds(1).toString(),
                "endsAt" to Instant.now().plusSeconds(60).toString(),
                "affectedRatio" to 1.0,
                "fault" to "NONE",
                "extraDelayMs" to 600,
            ),
        )

        val startedAt = System.currentTimeMillis()
        val approved = approve(newPaymentId(), using = patientClient)

        assertEquals("APPROVED", approved["status"].asString())
        assertTrue(System.currentTimeMillis() - startedAt >= 600)
    }

    @Test
    fun `장애 구간을 지우면 바로 정상으로 돌아온다`() {
        putAdmin(
            "outage",
            mapOf(
                "startsAt" to Instant.now().minusSeconds(1).toString(),
                "endsAt" to Instant.now().plusSeconds(60).toString(),
            ),
        )
        assertThrows<HttpServerErrorException> { approve(newPaymentId()) }

        patientClient.delete().uri("/pg/admin/outage").retrieve().toBodilessEntity()

        assertEquals("APPROVED", approve(newPaymentId())["status"].asString())
    }
}
