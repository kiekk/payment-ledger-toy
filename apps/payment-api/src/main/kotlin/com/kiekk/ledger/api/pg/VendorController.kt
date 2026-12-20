package com.kiekk.ledger.api.pg

import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@RestController
class VendorController(
    private val router: VendorRouter,
) {

    /** 이 서버가 판정한 벤더별 상태와 지금 적용 중인 가중치. 서버마다 다를 수 있다 */
    @GetMapping("/internal/vendors")
    fun vendors(): List<VendorStatus> = router.status()
}
