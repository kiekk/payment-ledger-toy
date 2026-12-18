package com.kiekk.ledger.api.invariant

import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@RestController
class InvariantController(
    private val invariantChecker: InvariantChecker,
) {

    @GetMapping("/internal/invariants")
    fun check(): InvariantReport = invariantChecker.checkAll()
}
