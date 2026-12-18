package com.kiekk.ledger.api.invariant

/**
 * 불변식 하나. [violationSql] 은 위반한 대상마다 한 행을 돌려주며
 * `subject`, `detail` 두 텍스트 컬럼을 가져야 한다. 위반이 없으면 0행이다.
 */
data class Invariant(
    val id: String,
    val description: String,
    val violationSql: String,
)

data class InvariantViolation(
    val invariantId: String,
    val subject: String,
    val detail: String,
)

data class InvariantResult(
    val id: String,
    val description: String,
    val violations: List<InvariantViolation>,
) {
    val passed: Boolean get() = violations.isEmpty()
}

data class InvariantReport(
    val results: List<InvariantResult>,
) {
    val passed: Boolean get() = results.all { it.passed }
}
