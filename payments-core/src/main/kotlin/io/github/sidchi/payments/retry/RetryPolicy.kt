package io.github.sidchi.payments.retry

import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.Decline
import io.github.sidchi.payments.domain.DeclineReason
import io.github.sidchi.payments.domain.FailureReason
import io.github.sidchi.payments.domain.RecoveryAction
import java.time.Duration
import java.time.Instant
import kotlin.random.Random

/** Why a retry run ended. */
public enum class StopReason {
    /** The charge was approved. */
    APPROVED,

    /** A hard decline: this credential will not succeed as-is. See the decline's `recoveryAction`. */
    HARD_DECLINE,

    /** A soft decline that needs the customer on-session (3-D Secure), which no automatic retry can provide. */
    AUTHENTICATION_REQUIRED,

    /** A soft decline the policy has no retry rule for. */
    NO_RETRY_RULE,

    /** The request itself is invalid; sending it again would fail the same way. */
    INVALID_REQUEST,

    /** A card-network reattempt rule forbids another attempt on this credential for now, or for good. */
    REATTEMPT_BLOCKED,

    /** The backoff for this kind of failure or decline has no retries left. */
    RETRIES_EXHAUSTED,

    /** The run reached [RetryPolicy.maxAttempts]. */
    MAX_ATTEMPTS,

    /** The next attempt would fall outside [RetryPolicy.window]. */
    WINDOW_EXHAUSTED,
}

/** The kind of non-approval being retried; selects the backoff and labels logs and metrics. */
public enum class RetryCategory {
    /** A soft decline the issuer may approve later (insufficient funds, do not honor). */
    SOFT_DECLINE,

    /** The processor refused before processing (HTTP 503); nothing was charged. */
    TRANSIENT_FAILURE,

    /** The processor throttled the request (HTTP 429); nothing was charged. */
    RATE_LIMITED,

    /** Timeout or dropped connection: the charge may exist, so the retry looks it up first. */
    UNKNOWN_OUTCOME,
}

/** What to do after an attempt. */
public sealed interface RetryDecision {
    /** Try again after [delay]. */
    public data class Retry(
        /** Wait before the next attempt, jitter included. */
        public val delay: Duration,
        /** What is being retried. */
        public val category: RetryCategory,
    ) : RetryDecision

    /** Stop the run. */
    public data class Stop(
        /** Why. */
        public val reason: StopReason,
    ) : RetryDecision
}

/**
 * Decides, from the decline taxonomy and the run so far, whether and when to try a charge again.
 *
 * | Last result | Decision |
 * |---|---|
 * | `Approved` | stop ([StopReason.APPROVED]) |
 * | hard decline (stolen card, closed account, fraud, unknown code) | stop ([StopReason.HARD_DECLINE]) |
 * | soft decline needing authentication | stop ([StopReason.AUTHENTICATION_REQUIRED]) |
 * | soft decline with a rule in [softDeclineBackoff] | retry on that schedule, counted per reason |
 * | `Failed(INVALID_REQUEST)` | stop ([StopReason.INVALID_REQUEST]) |
 * | `Failed(REATTEMPT_BLOCKED)` | stop ([StopReason.REATTEMPT_BLOCKED]) |
 * | `Failed(RATE_LIMITED)` | retry on [rateLimitBackoff] |
 * | any other `Failed` | retry on [failureBackoff] (a timeout's retry looks the charge up first) |
 *
 * Every retry must also fit two run-wide budgets: at most [maxAttempts] requests sent to the processor, and the next
 * attempt no later than [window] after the first. Card networks cap how often a declined transaction may be
 * reattempted within a period, and penalize merchants that exceed it; set both at or below the strictest rule that
 * applies to you.
 *
 * Failure backoffs are indexed by consecutive failures, so a decline in between resets them. Soft-decline schedules
 * are indexed by how many declines of that reason the run has seen.
 *
 * Stateless and thread-safe.
 */
public class RetryPolicy(
    /** Most requests one run may send to the processor, first attempt included. Lookups don't count. */
    public val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    /** Longest span from the first attempt to the start of the last one. */
    public val window: Duration = DEFAULT_WINDOW,
    /** Backoff for processor errors and unknown outcomes. */
    public val failureBackoff: Backoff = DEFAULT_FAILURE_BACKOFF,
    /** Backoff for throttling (HTTP 429). */
    public val rateLimitBackoff: Backoff = DEFAULT_RATE_LIMIT_BACKOFF,
    /** Retry schedule per soft-decline reason. Reasons left out are not retried. */
    public val softDeclineBackoff: Map<DeclineReason.Soft, Backoff> = DEFAULT_SOFT_DECLINE_BACKOFF,
) {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be at least 1, was $maxAttempts" }
        require(!window.isNegative) { "window must not be negative, was $window" }
        val notRetryable = softDeclineBackoff.keys.filter { it.recoveryAction != RecoveryAction.RETRY_LATER }
        require(notRetryable.isEmpty()) {
            "Only soft declines whose recovery action is RETRY_LATER can be retried automatically, not $notRetryable"
        }
    }

    /**
     * Decides what follows the last attempt in [history]. [history] must already contain that attempt; [random]
     * supplies jitter.
     */
    public fun decide(history: RetryHistory, now: Instant, random: Random): RetryDecision {
        val result = requireNotNull(history.lastResult) { "Cannot decide on a run with no attempts" }
        val decision = when (result) {
            is ChargeResult.Approved -> RetryDecision.Stop(StopReason.APPROVED)
            is ChargeResult.Declined -> afterDecline(result.decline, history, random)
            is ChargeResult.Failed -> afterFailure(result.reason, history, random)
        }
        return if (decision is RetryDecision.Retry) withinBudget(decision, history, now) else decision
    }

    /**
     * Why a run resumed at [now] may not make another attempt, or `null` when it may. Checked before resuming a
     * scheduled retry, since a job may run long after the time it was scheduled for.
     */
    public fun budgetExhausted(history: RetryHistory, now: Instant): StopReason? {
        val first = history.firstAttemptAt
        return when {
            first == null -> null
            history.chargeAttempts >= maxAttempts -> StopReason.MAX_ATTEMPTS
            now.isAfter(first.plus(window)) -> StopReason.WINDOW_EXHAUSTED
            else -> null
        }
    }

    private fun afterDecline(decline: Decline, history: RetryHistory, random: Random): RetryDecision =
        when (val reason = decline.reason) {
            is DeclineReason.Hard -> RetryDecision.Stop(StopReason.HARD_DECLINE)
            is DeclineReason.Soft -> when (reason.recoveryAction) {
                RecoveryAction.AUTHENTICATE_CUSTOMER -> RetryDecision.Stop(StopReason.AUTHENTICATION_REQUIRED)
                RecoveryAction.RETRY_LATER -> softDeclineBackoff[reason]
                    ?.let { retry(it, history.declinesFor(reason), RetryCategory.SOFT_DECLINE, random) }
                    ?: RetryDecision.Stop(StopReason.NO_RETRY_RULE)
                RecoveryAction.UPDATE_PAYMENT_METHOD,
                RecoveryAction.DO_NOT_RETRY,
                -> RetryDecision.Stop(StopReason.NO_RETRY_RULE)
            }
        }

    private fun afterFailure(reason: FailureReason, history: RetryHistory, random: Random): RetryDecision {
        val failures = history.consecutiveFailures
        return when {
            reason == FailureReason.REATTEMPT_BLOCKED -> RetryDecision.Stop(StopReason.REATTEMPT_BLOCKED)
            !reason.isTransient -> RetryDecision.Stop(StopReason.INVALID_REQUEST)
            reason == FailureReason.RATE_LIMITED ->
                retry(rateLimitBackoff, failures, RetryCategory.RATE_LIMITED, random)
            !reason.outcomeKnown -> retry(failureBackoff, failures, RetryCategory.UNKNOWN_OUTCOME, random)
            else -> retry(failureBackoff, failures, RetryCategory.TRANSIENT_FAILURE, random)
        }
    }

    private fun retry(backoff: Backoff, retryNumber: Int, category: RetryCategory, random: Random): RetryDecision =
        backoff.delayBefore(retryNumber, random)
            ?.let { RetryDecision.Retry(it, category) }
            ?: RetryDecision.Stop(StopReason.RETRIES_EXHAUSTED)

    private fun withinBudget(retry: RetryDecision.Retry, history: RetryHistory, now: Instant): RetryDecision {
        val first = checkNotNull(history.firstAttemptAt)
        return when {
            history.chargeAttempts >= maxAttempts -> RetryDecision.Stop(StopReason.MAX_ATTEMPTS)
            now.plus(retry.delay).isAfter(first.plus(window)) -> RetryDecision.Stop(StopReason.WINDOW_EXHAUSTED)
            else -> retry
        }
    }

    /** Defaults: sensible starting points for subscription renewals, not network rules. Tune them to your data. */
    public companion object {
        /** Run-wide cap on requests sent to the processor. */
        public const val DEFAULT_MAX_ATTEMPTS: Int = 15

        /** Run-wide window, measured from the first attempt. */
        public val DEFAULT_WINDOW: Duration = Duration.ofDays(30)

        /** 250 ms, 500 ms, 1 s, 2 s (full jitter), then give up: a processor error that outlasts this is an outage. */
        public val DEFAULT_FAILURE_BACKOFF: Backoff = ExponentialBackoff(
            initial = Duration.ofMillis(250),
            max = Duration.ofSeconds(4),
            maxRetries = 4,
        )

        /** 1 s, 2 s, 4 s (full jitter): throttling clears quickly or not at all. */
        public val DEFAULT_RATE_LIMIT_BACKOFF: Backoff = ExponentialBackoff(
            initial = Duration.ofSeconds(1),
            max = Duration.ofSeconds(8),
            maxRetries = 3,
        )

        private val DAILY_SPREAD: Duration = Duration.ofHours(2)

        /**
         * Retry schedules for soft declines.
         *
         * - Funds and limit declines are retried over days, roughly tracking pay cycles; retrying minutes later only
         *   burns attempts against the network cap.
         * - Issuer outages and processing errors usually clear in minutes, so they back off exponentially from
         *   seconds.
         * - [DeclineReason.AuthenticationRequired] is absent: it needs the customer, not a retry.
         */
        public val DEFAULT_SOFT_DECLINE_BACKOFF: Map<DeclineReason.Soft, Backoff> = mapOf(
            DeclineReason.InsufficientFunds to
                FixedSchedule.of(days(1), days(3), days(5), days(7), spread = DAILY_SPREAD),
            DeclineReason.ExceedsLimit to FixedSchedule.of(days(1), days(3), days(7), spread = DAILY_SPREAD),
            DeclineReason.DoNotHonor to FixedSchedule.of(days(1), days(3), days(7), spread = DAILY_SPREAD),
            DeclineReason.IssuerUnavailable to ExponentialBackoff(
                initial = Duration.ofSeconds(5),
                max = Duration.ofMinutes(15),
                maxRetries = 5,
            ),
            DeclineReason.ProcessingError to ExponentialBackoff(
                initial = Duration.ofSeconds(1),
                max = Duration.ofSeconds(30),
                maxRetries = 3,
            ),
        )

        private fun days(n: Long): Duration = Duration.ofDays(n)
    }
}
