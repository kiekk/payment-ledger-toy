package com.kiekk.ledger.api

import org.springframework.beans.factory.annotation.Value
import org.springframework.context.event.ContextClosedEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import java.lang.management.ManagementFactory
import java.time.Duration

/**
 * 이 서버 프로세스. 같은 DB 를 쓰는 서버가 여러 대이므로, 누가 선점했고 누가 판정했는지 남길 이름이 필요하다.
 * 종료가 시작됐는지도 여기서 본다. 워커는 [stopping] 이 되면 새로 선점하지 않고, 이미 선점한 건은 돌려놓는다.
 */
@Component
class ServerInstance(
    @Value("\${ledger.instance-id:}") configuredId: String,
    /** 종료 신호를 받고 종료 절차에 들어가기 전에 기다리는 시간. 그동안 준비 상태는 내려가 있고 요청과 워커는 그대로 돈다 */
    @Value("\${ledger.shutdown.drain-delay:0s}") private val drainDelay: Duration = Duration.ZERO,
) {
    /** 설정하지 않으면 프로세스 ID 와 호스트 이름으로 만든다 */
    val id: String = configuredId.ifBlank { ManagementFactory.getRuntimeMXBean().name }.take(64)

    @Volatile
    var stopping: Boolean = false

    /**
     * 종료 신호를 받으면 가장 먼저 불린다. 빈이 정리되기 전이고, 준비 상태(/actuator/health/readiness)는 이미 내려간 뒤다.
     * 로드밸런서가 준비 상태를 읽고 이 서버를 뺄 때까지 [drainDelay] 만큼 평소처럼 요청을 받는다.
     * 바로 내려가면 그 사이에 이 서버로 온 요청이 연결 실패를 본다.
     */
    @EventListener(ContextClosedEvent::class)
    fun onContextClosed() {
        if (!drainDelay.isZero) Thread.sleep(drainDelay.toMillis())
        stopping = true
    }
}
