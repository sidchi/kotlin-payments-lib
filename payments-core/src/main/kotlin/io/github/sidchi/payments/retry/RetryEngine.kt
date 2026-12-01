package io.github.sidchi.payments.retry

import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.gateway.PaymentGateway
import io.github.sidchi.payments.time.Sleeper
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlin.random.Random

/** How a [RetryEngine.execute] call ended. Every outcome carries the updated [history]. */
public sealed interface RetryOutcome {
    /** The last attempt's result. Its key is the attempt's key ([RetryKeys]), not necessarily the base key. */
    public val result: ChargeResult

    /** The run so far, to persist or inspect. */
    public val history: RetryHistory

    /** The charge was approved. */
    public data class Succeeded(
        override val result: ChargeResult.Approved,
        override val history: RetryHistory,
    ) : RetryOutcome

    /** The run is over without an approval; [reason] says why and what the caller should do next. */
    public data class GaveUp(
        override val result: ChargeResult,
        /** Why the run stopped. */
        public val reason: StopReason,
        override val history: RetryHistory,
    ) : RetryOutcome

    /**
     * The next retry is too far off to wait for in-process. Persist [history] and call [RetryEngine.execute] again
     * with it at or after [nextAttemptAt].
     */
    public data class Scheduled(
        override val result: ChargeResult,
        /** Earliest time to resume. */
        public val nextAttemptAt: Instant,
        override val history: RetryHistory,
    ) : RetryOutcome
}

/**
 * Charges through one [PaymentGateway], retrying according to a [RetryPolicy].
 *
 * Retries live on two time scales. Short delays (a 503, a timeout, an issuer stand-in hiccup) are waited out in-process
 * with [sleeper]. Long ones (insufficient funds: try again in three days) can't hold a thread, so the engine returns
 * [RetryOutcome.Scheduled] and the caller's job scheduler resumes the run later with the returned [RetryHistory]. One
 * policy covers both; [maxInlineDelay] is the line between them.
 *
 * Each attempt is safe to repeat:
 *
 * - **Same key after a failure, new key after a decline** ([RetryKeys]). A retry after a timeout or 503 can't create a
 *   second charge; a retry after a decline really does ask the issuer again rather than replaying the old decline.
 * - **Look up before re-sending an unknown outcome.** After a timeout the engine first calls
 *   [PaymentGateway.lookup]; if the processor already has an approval or decline for the key, that becomes the
 *   attempt's result and nothing is sent. If the lookup finds nothing (or fails), the same key is re-sent.
 * - **Finished runs stay finished.** Resuming a stopped history throws; resuming a scheduled one before its time
 *   returns it unchanged, so an early or duplicated job trigger is harmless.
 *
 * Thread-safe: concurrent runs may share one engine. Concurrent runs for the *same* base key must be prevented by the
 * caller, e.g. with [io.github.sidchi.payments.idempotency.IdempotentChargeExecutor] keyed by [RetryHistory.nextKey].
 *
 * @param random source of jitter; pass a seeded instance for reproducible tests.
 */
public class RetryEngine(
    private val gateway: PaymentGateway,
    private val policy: RetryPolicy = RetryPolicy(),
    private val clock: Clock = Clock.systemUTC(),
    private val sleeper: Sleeper = Sleeper.REAL,
    /** Longest delay waited out in-process; anything longer is returned as [RetryOutcome.Scheduled]. */
    public val maxInlineDelay: Duration = DEFAULT_MAX_INLINE_DELAY,
    private val random: Random = Random.Default,
) {
    private val randomLock = Any()

    init {
        require(!maxInlineDelay.isNegative) { "maxInlineDelay must not be negative, was $maxInlineDelay" }
    }

    /**
     * Attempts [request] (whose key is the run's base key), retrying until it is approved, the policy gives up, or the
     * next retry is further away than [maxInlineDelay].
     *
     * Pass the [RetryOutcome.history] of a [RetryOutcome.Scheduled] outcome to resume that run.
     */
    public fun execute(
        request: ChargeRequest,
        history: RetryHistory = RetryHistory.start(request.idempotencyKey),
    ): RetryOutcome {
        require(history.baseKey == request.idempotencyKey) {
            "History is for '${history.baseKey}' but the request's key is '${request.idempotencyKey}'"
        }
        check(!history.isFinished) { "The run for '${history.baseKey}' already stopped: ${history.stopReason}" }
        return resumeBlocker(history) ?: runAttempts(request, history)
    }

    /** An outcome that ends a resumed run before it attempts anything, or `null` to proceed. */
    private fun resumeBlocker(history: RetryHistory): RetryOutcome? {
        val last = history.lastResult ?: return null
        val now = clock.instant()
        val notBefore = history.nextAttemptAt
        val exhausted = policy.budgetExhausted(history, now)
        return when {
            notBefore != null && now.isBefore(notBefore) -> RetryOutcome.Scheduled(last, notBefore, history)
            exhausted != null -> RetryOutcome.GaveUp(last, exhausted, history.stopped(exhausted))
            else -> null
        }
    }

    private fun runAttempts(request: ChargeRequest, start: RetryHistory): RetryOutcome {
        var history = start
        while (true) {
            history = history.plus(attempt(request, history))
            val decision = synchronized(randomLock) { policy.decide(history, clock.instant(), random) }
            when (decision) {
                is RetryDecision.Stop -> return stop(history, decision.reason)
                is RetryDecision.Retry -> {
                    if (decision.delay > maxInlineDelay) {
                        val at = clock.instant().plus(decision.delay)
                        return RetryOutcome.Scheduled(checkNotNull(history.lastResult), at, history.scheduled(at))
                    }
                    sleeper.sleep(decision.delay)
                }
            }
        }
    }

    private fun attempt(request: ChargeRequest, history: RetryHistory): Attempt {
        val number = history.attempts.size + 1
        val key = history.nextKey
        val startedAt = clock.instant()
        // Only a decision recorded by the processor resolves an unknown outcome; anything else means "re-send".
        val recorded = if (history.needsLookup) {
            gateway.lookup(key)?.takeIf { it !is ChargeResult.Failed }
        } else {
            null
        }
        return if (recorded != null) {
            Attempt(number, key, startedAt, recorded, AttemptSource.LOOKUP)
        } else {
            val attemptRequest = if (key == request.idempotencyKey) request else request.copy(idempotencyKey = key)
            Attempt(number, key, startedAt, gateway.charge(attemptRequest), AttemptSource.CHARGE)
        }
    }

    private fun stop(history: RetryHistory, reason: StopReason): RetryOutcome {
        val stopped = history.stopped(reason)
        return when (val result = checkNotNull(history.lastResult)) {
            is ChargeResult.Approved -> RetryOutcome.Succeeded(result, stopped)
            else -> RetryOutcome.GaveUp(result, reason, stopped)
        }
    }

    /** Defaults. */
    public companion object {
        /** Delays up to this long are slept through; longer ones are scheduled. */
        public val DEFAULT_MAX_INLINE_DELAY: Duration = Duration.ofSeconds(10)
    }
}
