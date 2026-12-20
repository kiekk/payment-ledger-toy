package com.kiekk.ledger.api.pg

import java.util.random.RandomGenerator

/**
 * 새 결제를 보낼 벤더를 고른다. 평소에도 가중치대로 나눠 보낸다.
 * 한쪽으로만 보내다가 장애가 났을 때 처음으로 다른 쪽에 보내면, 전환 경로가 그 순간에 처음 실행된다.
 */
class VendorRouter(
    private val vendors: List<VendorProperties>,
    private val health: VendorHealth,
    private val random: RandomGenerator,
) {

    /** 차단되지 않은 벤더 가운데 하나. 모두 차단이면 null 이다 */
    fun pick(): String? {
        val candidates = vendors.map { it.name to it.weight * health.weightFactor(it.name) }
            .filter { (name, _) -> health.allows(name) }
        if (candidates.isEmpty()) return null

        val total = candidates.sumOf { it.second }
        // 남은 벤더가 가중치 0 인 대기 벤더뿐이다.
        if (total <= 0.0) return candidates.first().first

        var point = random.nextDouble() * total
        for ((name, weight) in candidates) {
            point -= weight
            if (point < 0) return name
        }
        return candidates.last { it.second > 0 }.first
    }

    fun status(): List<VendorStatus> = vendors.map {
        VendorStatus(it.name, health.state(it.name), it.weight, it.weight * health.weightFactor(it.name))
    }
}

data class VendorStatus(val vendor: String, val state: VendorState, val weight: Int, val effectiveWeight: Double)
