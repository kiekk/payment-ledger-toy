package com.kiekk.ledger.api.callback

import org.springframework.core.env.Environment
import org.springframework.stereotype.Component

/**
 * PG 에 알려 줄 콜백 주소. `ledger.callback.base-url` 이 비어 있으면 콜백을 받지 않는다(null).
 * 값을 부를 때마다 읽는다. 임의 포트로 뜨는 테스트에서는 서버가 뜬 뒤에야 포트가 정해지기 때문이다.
 */
@Component
class CallbackUrl(
    private val environment: Environment,
) {
    fun forVendor(vendor: String): String? =
        environment.getProperty("ledger.callback.base-url")
            ?.takeIf { it.isNotBlank() }
            ?.let { "${it.trimEnd('/')}/api/v1/pg/$vendor/callbacks" }
}
