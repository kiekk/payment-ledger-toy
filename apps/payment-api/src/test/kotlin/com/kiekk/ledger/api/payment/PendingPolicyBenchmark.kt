package com.kiekk.ledger.api.payment

import com.kiekk.ledger.api.pg.VendorState
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.web.client.RestClient
import java.io.File
import java.time.Duration
import kotlin.test.assertEquals

/**
 * 측정: 벤더 A 가 전체 장애일 때 확인 중에 묶인 결제를 두 정책이 어떻게 다루는가.
 *
 * 각본은 두 정책이 같다. 주문 20건이 A 로 나갔다가 모두 응답을 못 받는다. 그중 절반은 A 가 실제로 승인했다(콜백 유실).
 * A 가 차단된 뒤 회원이 주문마다 한 번씩 다시 시도하고, A 가 돌아온 뒤 아직 승인되지 않은 주문을 한 번 더 시도한다.
 * 시계는 멈춰 있고 각본이 옮긴다. 빌드에서는 빠진다: ./gradlew :apps:payment-api:benchmark --tests '*PendingPolicy*'
 */
@Tag("benchmark")
abstract class PendingPolicyBenchmark(private val policy: String) : PaymentTestSupport() {

    private val pgB: RestClient by lazy { RestClient.create(pgMockB.baseUrl) }
    private val orders = 1..20

    private fun approvedOrders(): Int =
        jdbc.sql("SELECT count(DISTINCT order_id) FROM payment WHERE status = 'APPROVED'").query(Int::class.java).single()

    @Test
    fun `정책별로 회원이 겪는 일과 이중 승인을 잰다`() {
        orders.forEach { pgScenario(it.toLong(), step(responseFault = "SERVER_ERROR", processBeforeFault = it % 2 == 0, callbackDrop = true)) }
        orders.forEach { pay(orderId = "order-$it", cardAmount = 1_000) }
        clock.advance(Duration.ofSeconds(5))
        vendorHealth.record("A", failed = true, elapsed = Duration.ZERO)
        assertEquals(VendorState.OPEN, vendorHealth.state("A"))

        // A 가 차단인 동안 회원이 다시 시도한다.
        val duringOutage = orders.map { pay(orderId = "order-$it", cardAmount = 1_000, idempotencyKey = "retry1-$it").status.value() }
        val approvedDuringOutage = approvedOrders()
        val doubleApproved = checker.checkOrderApprovals().violations.size

        // A 가 돌아왔다. 대기 시간(30초)이 지난 뒤 복구와 부수효과가 돈다.
        clock.advance(Duration.ofSeconds(30))
        orders.forEach { ageBy(it.toLong(), seconds = 61) }
        repeat(2) {
            recovery.recoverOnce()
            makeDue("side_effect")
            sideEffectWorker.processOnce()
        }
        val approvedAfterReturn = approvedOrders()

        // 아직 승인되지 않은 주문을 회원이 한 번 더 시도한다.
        val unapproved = orders.filter { repository.findLiveByOrderId("order-$it")?.status != PaymentStatus.APPROVED }
        val afterReturn = unapproved.map { pay(orderId = "order-$it", cardAmount = 1_000, idempotencyKey = "retry2-$it").status.value() }

        val pgCancels = attempts().count { it["operation"] == "CANCEL" }
        val report = checker.checkAll()
        val line = "| $policy | ${duringOutage.count { it == 409 }} | $approvedDuringOutage | ${approvedAfterReturn - approvedDuringOutage} | " +
            "${afterReturn.size} | ${approvedOrders()} | $doubleApproved | $pgCancels | ${report.results.filterNot { it.passed }.map { it.id }} |"
        println("PENDING-POLICY $line")
        File("build/reports/benchmark").mkdirs()
        File("build/reports/benchmark/pending-policy.md").appendText("$line\n")
        assertEquals(20 to true, approvedOrders() to report.passed)
        assertEquals(20_000, (pgLedger()["approvedAmount"] as Int) + (pgB.get().uri("/pg/admin/ledger").retrieve().body(Map::class.java)!!["approvedAmount"] as Int))
    }
}

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["ledger.pg.pending-policy=WAIT"])
class WaitPolicyBenchmark : PendingPolicyBenchmark("WAIT")

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["ledger.pg.pending-policy=RETRY_OTHER_VENDOR"])
class RetryOtherVendorPolicyBenchmark : PendingPolicyBenchmark("RETRY_OTHER_VENDOR")
