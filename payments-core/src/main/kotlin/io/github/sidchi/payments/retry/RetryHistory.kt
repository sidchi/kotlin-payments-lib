package io.github.sidchi.payments.retry

import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.DeclineReason
import io.github.sidchi.payments.domain.IdempotencyKey
import java.security.MessageDigest
import java.time.Instant

/** How an attempt obtained its result. */
public enum class AttemptSource {
    /** The request was sent to the processor ([io.github.sidchi.payments.gateway.PaymentGateway.charge]). */
    CHARGE,

    /**
     * The previous attempt's outcome was unknown and the processor reported what had happened to it
     * ([io.github.sidchi.payments.gateway.PaymentGateway.lookup]); nothing was sent.
     */
    LOOKUP,
}

/** One step of a retry run. */
public data class Attempt(
    /** 1-based position in the run. */
    public val number: Int,
    /** Key sent to (or looked up at) the processor; see [RetryKeys]. */
    public val idempotencyKey: IdempotencyKey,
    /** When the attempt started. */
    public val startedAt: Instant,
    /** What the processor answered. */
    public val result: ChargeResult,
    /** Whether a charge was sent or an earlier one was looked up. */
    public val source: AttemptSource = AttemptSource.CHARGE,
) {
    init {
        require(number >= 1) { "Attempt numbers start at 1, was $number" }
        require(result.idempotencyKey == idempotencyKey) {
            "Attempt $number used key '$idempotencyKey' but its result is for '${result.idempotencyKey}'"
        }
    }
}

/**
 * Everything a [RetryPolicy] needs to decide what happens next, and everything a billing job needs to persist
 * between a [RetryOutcome.Scheduled] retry and the next run.
 *
 * Immutable; [RetryEngine] returns a new history with every outcome.
 */
public data class RetryHistory(
    /** The caller's idempotency key for the business event (e.g. `"sub_123:renewal:2026-12"`). */
    public val baseKey: IdempotencyKey,
    /** Attempts so far, oldest first. */
    public val attempts: List<Attempt> = emptyList(),
    /** Earliest time the next attempt may run, when a retry was scheduled. */
    public val nextAttemptAt: Instant? = null,
    /** Why the run ended, once it has. A finished run must not be resumed. */
    public val stopReason: StopReason? = null,
) {
    init {
        attempts.forEachIndexed { index, attempt ->
            require(attempt.number == index + 1) { "Attempts must be numbered 1..n in order, found ${attempt.number}" }
        }
    }

    /** True once the run has stopped (approved or given up). */
    public val isFinished: Boolean get() = stopReason != null

    /** Start of the first attempt; the retry window is measured from here. */
    public val firstAttemptAt: Instant? get() = attempts.firstOrNull()?.startedAt

    /** The most recent result. */
    public val lastResult: ChargeResult? get() = attempts.lastOrNull()?.result

    /** Requests actually sent to the processor; lookups don't count. */
    public val chargeAttempts: Int get() = attempts.count { it.source == AttemptSource.CHARGE }

    /** Declines received so far. Each one moves the run to a fresh key ([nextKey]). */
    public val declines: Int get() = attempts.count { it.result is ChargeResult.Declined }

    /** Failures (no issuer decision) at the end of the run, since the last approval or decline. */
    public val consecutiveFailures: Int get() = attempts.takeLastWhile { it.result is ChargeResult.Failed }.size

    /** Declines so far whose normalized reason is [reason]. */
    public fun declinesFor(reason: DeclineReason): Int =
        attempts.count { (it.result as? ChargeResult.Declined)?.decline?.reason == reason }

    /**
     * True when the last attempt's outcome is unknown (timeout, dropped connection): the charge may exist, so the next
     * attempt asks the processor before re-sending.
     */
    public val needsLookup: Boolean
        get() = (lastResult as? ChargeResult.Failed)?.reason?.outcomeKnown == false

    /** The key the next attempt uses. */
    public val nextKey: IdempotencyKey get() = RetryKeys.forGeneration(baseKey, declines)

    internal fun plus(attempt: Attempt): RetryHistory =
        copy(attempts = attempts + attempt, nextAttemptAt = null)

    internal fun scheduled(at: Instant): RetryHistory = copy(nextAttemptAt = at)

    internal fun stopped(reason: StopReason): RetryHistory = copy(nextAttemptAt = null, stopReason = reason)

    /** Factories. */
    public companion object {
        /** A new, empty run for [baseKey]. */
        public fun start(baseKey: IdempotencyKey): RetryHistory = RetryHistory(baseKey)
    }
}

/**
 * Derives the idempotency key for each attempt of a retry run.
 *
 * Processors remember the *result* of a key, declines included: re-sending a declined request under the same key
 * replays the old decline without asking the issuer again. So the rule is:
 *
 * - After a failure with no issuer decision (timeout, 503, 429), retry under the **same** key. If the first attempt
 *   did reach the processor, the key turns the retry into a replay instead of a second charge.
 * - After a decline, the issuer has answered; the next attempt is a new authorization and needs a **new** key.
 *
 * Generation 0 is the caller's key unchanged; generation `n` appends `":retry-n"`. Keys too long for the suffix are
 * replaced by their SHA-256 so derived keys stay within [IdempotencyKey.MAX_LENGTH] and distinct base keys never
 * collide.
 */
public object RetryKeys {
    private const val SUFFIX = ":retry-"

    /** Key for the attempts that follow [generation] declines. */
    public fun forGeneration(baseKey: IdempotencyKey, generation: Int): IdempotencyKey {
        require(generation >= 0) { "Generation must not be negative, was $generation" }
        if (generation == 0) return baseKey
        val suffix = SUFFIX + generation
        val candidate = baseKey.value + suffix
        return if (candidate.length <= IdempotencyKey.MAX_LENGTH) {
            IdempotencyKey(candidate)
        } else {
            IdempotencyKey(sha256Hex(baseKey.value) + suffix)
        }
    }

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
