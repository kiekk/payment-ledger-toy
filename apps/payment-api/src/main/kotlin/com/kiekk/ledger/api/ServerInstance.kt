package com.kiekk.ledger.api

import org.springframework.beans.factory.annotation.Value
import org.springframework.context.event.ContextClosedEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import java.lang.management.ManagementFactory

/**
 * 이 서버 프로세스. 같은 DB 를 쓰는 서버가 여러 대이므로, 누가 선점했고 누가 판정했는지 남길 이름이 필요하다.
 * 종료가 시작됐는지도 여기서 본다. 워커는 [stopping] 이 되면 새로 선점하지 않고, 이미 선점한 건은 돌려놓는다.
 */
@Component
class ServerInstance(
    @Value("\${ledger.instance-id:}") configuredId: String,
) {
    /** 설정하지 않으면 프로세스 ID 와 호스트 이름으로 만든다 */
    val id: String = configuredId.ifBlank { ManagementFactory.getRuntimeMXBean().name }.take(64)

    @Volatile
    var stopping: Boolean = false

    /** 종료 신호를 받으면 가장 먼저 불린다. 빈이 정리되기 전이다 */
    @EventListener(ContextClosedEvent::class)
    fun onContextClosed() {
        stopping = true
    }
}
