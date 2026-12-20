package com.kiekk.ledger.api.reconciliation

import org.springframework.format.annotation.DateTimeFormat
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import java.time.LocalDate

data class ReconciliationResponse(
    val run: ReconciliationRun,
    val diffs: List<ReconciliationDiff>,
)

@RestController
@RequestMapping("/internal/reconciliations")
class ReconciliationController(
    private val service: ReconciliationService,
) {

    /** 그 날짜(UTC)의 대사를 지금 돌린다. 다른 서버가 돌고 있으면 409 다 */
    @PostMapping
    fun run(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) date: LocalDate): ReconciliationResponse =
        try {
            when (val result = service.run(date)) {
                is ReconciliationResult.Completed -> get(result.runId)
                ReconciliationResult.Skipped -> throw ResponseStatusException(HttpStatus.CONFLICT, "대사가 이미 돌고 있다")
            }
        } catch (e: SettlementUnavailableException) {
            throw ResponseStatusException(HttpStatus.BAD_GATEWAY, e.message)
        }

    @GetMapping("/{runId}")
    fun get(@PathVariable runId: Long): ReconciliationResponse =
        service.find(runId)?.let { (run, diffs) -> ReconciliationResponse(run, diffs) }
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "대사 실행 기록이 없다")
}
