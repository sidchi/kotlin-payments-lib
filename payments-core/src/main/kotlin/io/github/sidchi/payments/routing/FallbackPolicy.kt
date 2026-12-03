package io.github.sidchi.payments.routing

import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.DeclineReason
import io.github.sidchi.payments.domain.FailureReason
import io.github.sidchi.payments.domain.RecoveryAction

/**
 * Decides which results a [ProcessorRouter] may cascade to the next processor in the same call.
 *
 * | Result | Cascade? | Why |
 * |---|---|---|
 * | `Approved` | never | done |
 * | `Failed` 503 / 429 | by default | rejected before processing; nothing was charged |
 * | `Failed` timeout / dropped connection | **never** | the first processor may have charged the card |
 * | `Failed(INVALID_REQUEST)` | not by default | the request, not the processor, is the problem |
 * | issuer unavailable, processing error | by default | another acquiring path may reach the issuer |
 * | insufficient funds, do not honor, limits | not by default | the issuer answers the same way via any processor |
 * | `AuthenticationRequired`, hard declines | never | needs the customer or a new credential |
 *
 * Unknown outcomes are refused at construction rather than merely left out of the defaults. Re-sending declines
 * through another processor still counts as a re-attempt under card-network retry rules, which is why only declines
 * about the *path* to the issuer cascade by default.
 *
 * Stateless and thread-safe.
 */
public class FallbackPolicy(
    /** Failures that move the charge to the next processor. Every one must have a known outcome. */
    public val cascadeOnFailures: Set<FailureReason> = DEFAULT_CASCADE_ON_FAILURES,
    /** Soft declines that move the charge to the next processor. Each must be retryable (`RETRY_LATER`). */
    public val cascadeOnDeclines: Set<DeclineReason.Soft> = DEFAULT_CASCADE_ON_DECLINES,
    /** Most processors one routed charge may call, so cascades can't stack timeouts indefinitely. */
    public val maxProcessorsAttempted: Int = DEFAULT_MAX_PROCESSORS_ATTEMPTED,
) {
    init {
        val unknownOutcomes = cascadeOnFailures.filterNot { it.outcomeKnown }
        require(unknownOutcomes.isEmpty()) {
            "Cannot cascade on $unknownOutcomes: the charge may already exist at the first processor, so sending it " +
                "to another one risks charging the customer twice. Retry the same processor with the same key instead."
        }
        val notRetryable = cascadeOnDeclines.filter { it.recoveryAction != RecoveryAction.RETRY_LATER }
        require(notRetryable.isEmpty()) {
            "Cannot cascade on $notRetryable: they need the customer or a new credential, not another processor"
        }
        require(maxProcessorsAttempted >= 1) {
            "maxProcessorsAttempted must be at least 1, was $maxProcessorsAttempted"
        }
    }

    /** True when [result] should be followed by an attempt at the next eligible processor. */
    public fun shouldCascade(result: ChargeResult): Boolean = when (result) {
        is ChargeResult.Approved -> false
        is ChargeResult.Failed -> result.reason in cascadeOnFailures
        is ChargeResult.Declined -> result.decline.reason.let { it is DeclineReason.Soft && it in cascadeOnDeclines }
    }

    /** Defaults and presets. */
    public companion object {
        /** Rejected-before-processing failures. */
        public val DEFAULT_CASCADE_ON_FAILURES: Set<FailureReason> =
            setOf(FailureReason.PROCESSOR_UNAVAILABLE, FailureReason.RATE_LIMITED)

        /** Declines about the path to the issuer rather than the cardholder's account. */
        public val DEFAULT_CASCADE_ON_DECLINES: Set<DeclineReason.Soft> =
            setOf(DeclineReason.IssuerUnavailable, DeclineReason.ProcessingError)

        /** Primary plus one fallback. */
        public const val DEFAULT_MAX_PROCESSORS_ATTEMPTED: Int = 2

        /** Never cascades: processors are only skipped when unsupported or their circuit is open. */
        public val FAILOVER_ONLY: FallbackPolicy = FallbackPolicy(emptySet(), emptySet(), Int.MAX_VALUE)
    }
}
