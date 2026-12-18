package com.kiekk.ledger.pgmock

import com.kiekk.ledger.pgmock.fault.ChaosConfig
import com.kiekk.ledger.pgmock.fault.ChaosFault
import com.kiekk.ledger.pgmock.fault.FaultDecider
import com.kiekk.ledger.pgmock.fault.FaultPlan
import com.kiekk.ledger.pgmock.fault.Operation
import com.kiekk.ledger.pgmock.fault.ResponseFault
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** 완료 기준 4: 확률 모드는 시드와 결제 ID 가 같으면 같은 장애를 낸다 */
class ChaosDeterminismTest {

    private val chaos = ChaosConfig(
        seed = 42,
        probabilities = mapOf(
            ChaosFault.DECLINE_LIMIT to 0.10,
            ChaosFault.TIMEOUT_PROCESSED to 0.10,
            ChaosFault.TIMEOUT_NOT_PROCESSED to 0.10,
            ChaosFault.SERVER_ERROR to 0.10,
            ChaosFault.CALLBACK_DUPLICATE to 0.20,
            ChaosFault.CALLBACK_DROP to 0.20,
        ),
    )
    private val ids = (1..10_000).map { "pay-$it" }

    private fun plans(config: ChaosConfig, order: List<String> = ids): Map<String, FaultPlan> =
        order.associateWith { FaultDecider.chaosPlan(config, it, Operation.APPROVE, 1) }

    @Test
    fun `같은 시드와 같은 결제 ID 면 같은 장애가 나온다`() {
        assertEquals(plans(chaos), plans(chaos))
    }

    @Test
    fun `요청 순서가 달라도 같은 결제는 같은 장애를 받는다`() {
        assertEquals(plans(chaos), plans(chaos, ids.shuffled()))
    }

    @Test
    fun `시드가 다르면 결과가 달라진다`() {
        assertNotEquals(plans(chaos), plans(chaos.copy(seed = 43)))
    }

    @Test
    fun `호출 순번이 다르면 같은 결제라도 따로 뽑는다`() {
        val first = ids.map { FaultDecider.chaosPlan(chaos, it, Operation.APPROVE, 1) }
        val second = ids.map { FaultDecider.chaosPlan(chaos, it, Operation.APPROVE, 2) }

        assertNotEquals(first, second)
    }

    @Test
    fun `장애 비율이 설정한 확률과 비슷하다`() {
        val result = plans(chaos).values

        fun ratio(predicate: (FaultPlan) -> Boolean) = result.count(predicate).toDouble() / result.size
        val declined = ratio { it.responseFault == ResponseFault.DECLINE_LIMIT }
        val timeoutProcessed = ratio { it.responseFault == ResponseFault.TIMEOUT && it.processBeforeFault }
        val timeoutNotProcessed = ratio { it.responseFault == ResponseFault.TIMEOUT && !it.processBeforeFault }
        val serverError = ratio { it.responseFault == ResponseFault.SERVER_ERROR }
        val normal = ratio { it.responseFault == ResponseFault.NONE }

        listOf(declined, timeoutProcessed, timeoutNotProcessed, serverError).forEach {
            assertTrue(it in 0.08..0.12, "ratio=$it")
        }
        assertTrue(normal in 0.57..0.63, "normal=$normal")
        // 콜백 장애는 응답이 정상인 건에서만 센다.
        val delivered = result.filter { it.responseFault == ResponseFault.NONE }
        val dropped = delivered.count { it.callback.drop }.toDouble() / delivered.size
        val duplicated = delivered.count { it.callback.copies == 2 }.toDouble() / delivered.size
        assertTrue(dropped in 0.17..0.23, "dropped=$dropped")
        assertTrue(duplicated in 0.17..0.23, "duplicated=$duplicated")
    }

    @Test
    fun `거절은 승인에만 나온다`() {
        val onlyDeclines = ChaosConfig(seed = 1, probabilities = mapOf(ChaosFault.DECLINE_LIMIT to 1.0))

        assertEquals(ResponseFault.DECLINE_LIMIT, FaultDecider.chaosPlan(onlyDeclines, "p", Operation.APPROVE, 1).responseFault)
        assertEquals(ResponseFault.NONE, FaultDecider.chaosPlan(onlyDeclines, "p", Operation.CANCEL, 1).responseFault)
        assertEquals(ResponseFault.NONE, FaultDecider.chaosPlan(onlyDeclines, "p", Operation.QUERY, 1).responseFault)
    }

    @Test
    fun `확률을 주지 않으면 항상 정상이다`() {
        assertTrue(plans(ChaosConfig.OFF).values.all { it == FaultPlan.NORMAL })
    }
}
