package io.github.sidchi.payments.observability

import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.retry.RetryOutcome

/**
 * Low-cardinality, snake_case labels shared by the metrics and logging observers, so a dashboard filter and a log
 * query use the same vocabulary (`outcome="declined"`, `reason="insufficient_funds"`).
 */
internal object EventLabels {
    const val NONE: String = "none"

    private val CAMEL_HUMP = Regex("([a-z0-9])([A-Z])")

    /** `approved`, `declined`, `failed`, or `not_found` for a lookup without a record. */
    fun outcome(result: ChargeResult?): String = when (result) {
        is ChargeResult.Approved -> "approved"
        is ChargeResult.Declined -> "declined"
        is ChargeResult.Failed -> "failed"
        null -> "not_found"
    }

    /** The normalized decline or failure reason, e.g. `insufficient_funds` or `timeout`; `none` otherwise. */
    fun reason(result: ChargeResult?): String = when (result) {
        is ChargeResult.Declined -> snakeCase(result.decline.reason.toString())
        is ChargeResult.Failed -> of(result.reason)
        is ChargeResult.Approved, null -> NONE
    }

    /** `succeeded`, `gave_up` or `scheduled`. */
    fun runResult(outcome: RetryOutcome): String = when (outcome) {
        is RetryOutcome.Succeeded -> "succeeded"
        is RetryOutcome.GaveUp -> "gave_up"
        is RetryOutcome.Scheduled -> "scheduled"
    }

    /** An enum constant as a label: `HALF_OPEN` → `half_open`. */
    fun of(value: Enum<*>): String = value.name.lowercase()

    /** `InsufficientFunds` → `insufficient_funds`. */
    fun snakeCase(name: String): String = CAMEL_HUMP.replace(name, "$1_$2").lowercase()
}
