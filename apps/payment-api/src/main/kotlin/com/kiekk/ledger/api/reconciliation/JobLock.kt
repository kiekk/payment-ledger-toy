package com.kiekk.ledger.api.reconciliation

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.UUID

/**
 * 한 번에 한 서버에서만 돌아야 하는 작업의 잠금.
 *
 * 잠금 행을 "없으면 넣고, 있으면 만료됐을 때만 가져오는" 한 문장으로 얻는다. 두 서버가 동시에 실행해도 한쪽만 1행을 받는다.
 * 만료 시각이 있어서 잠금을 쥔 서버가 죽어도 영원히 막히지 않는다. 대신 작업이 그보다 오래 걸리면 둘이 돌 수 있다.
 * 그래서 이 잠금은 "대체로 한 번"만 보장하고, 작업 자체는 두 번 돌아도 결과가 같게 만든다.
 */
@Component
class JobLock(
    private val jdbc: JdbcClient,
) {

    /** 얻었으면 풀 때 쓸 토큰을, 다른 쪽이 쥐고 있으면 null 을 돌려준다 */
    fun tryAcquire(name: String, lockFor: Duration): String? {
        val token = UUID.randomUUID().toString()
        val acquired = jdbc.sql(
            """
            INSERT INTO job_lock (name, locked_until, locked_at, locked_by)
            VALUES (:name, now() + (:lockMs * interval '1 millisecond'), now(), :token)
            ON CONFLICT (name) DO UPDATE
            SET locked_until = EXCLUDED.locked_until, locked_at = EXCLUDED.locked_at, locked_by = EXCLUDED.locked_by
            WHERE job_lock.locked_until < now()
            """.trimIndent(),
        ).param("name", name).param("lockMs", lockFor.toMillis()).param("token", token).update() == 1
        return token.takeIf { acquired }
    }

    /** 내가 얻은 잠금일 때만 푼다. 만료돼서 다른 쪽이 가져간 잠금은 건드리지 않는다 */
    fun release(name: String, token: String) {
        jdbc.sql("UPDATE job_lock SET locked_until = now() - interval '1 millisecond' WHERE name = :name AND locked_by = :token")
            .param("name", name).param("token", token).update()
    }
}
