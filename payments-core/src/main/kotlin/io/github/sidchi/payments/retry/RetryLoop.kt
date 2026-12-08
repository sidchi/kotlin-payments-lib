package io.github.sidchi.payments.retry

import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.observability.PaymentEvent
import io.github.sidchi.payments.observability.PaymentObserver
import io.github.sidchi.payments.observability.emitSafely
import java.time.Clock
import java.time.Duration
import kotlin.random.Random

/**
 * The retry loop shared by [RetryEngine] and [SuspendRetryEngine].
 *
 * [execute] is `inline` so that one implementation serves both: the engines pass the gateway calls and the wait as
 * lambdas, and in [SuspendRetryEngine] those lambdas suspend (a suspending charge, `delay` instead of a sleeping
 * thread). Keeping a single loop means the blocking and coroutine engines can't drift apart on the safety rules —
 * key generations, lookup-before-resend, budget checks — which is the part that must never differ.
 */
internal class RetryLoop(
    val policy: RetryPolicy,
    val clock: Clock,
    val maxInlineDelay: Duration,
    val random: Random,
    val observer: PaymentObserver,
) {
    // Random.Default is thread-safe, but a seeded Random is not; runs may share one engine.
    val randomLock = Any()

    init {
        require(!maxInlineDelay.isNegative) { "maxInlineDelay must not be negative, was $maxInlineDelay" }
    }

    inline fun execute(
        request: ChargeRequest,
        history: RetryHistory,
        lookup: (IdempotencyKey) -> ChargeResult?,
        charge: (ChargeRequest) -> ChargeResult,
        wait: (Duration) -> Unit,
    ): RetryOutcome {
        require(history.baseKey == request.idempotencyKey) {
            "History is for '${history.baseKey}' but the request's key is '${request.idempotencyKey}'"
        }
        check(!history.isFinished) { "The run for '${history.baseKey}' already stopped: ${history.stopReason}" }

        val outcome = resumeBlocker(history) ?: attemptUntilDone(request, history, lookup, charge, wait)
        observer.emitSafely(PaymentEvent.RetryExecuted(outcome))
        return outcome
    }

    /** Attempts, decides and waits until the policy stops the run or schedules it for later. */
    inline fun attemptUntilDone(
        request: ChargeRequest,
        start: RetryHistory,
        lookup: (IdempotencyKey) -> ChargeResult?,
        charge: (ChargeRequest) -> ChargeResult,
        wait: (Duration) -> Unit,
    ): RetryOutcome {
        var history = start
        while (true) {
            val number = history.attempts.size + 1
            val key = history.nextKey
            val startedAt = clock.instant()
            // Only a decision recorded by the processor resolves an unknown outcome; anything else means "re-send".
            val recorded = if (history.needsLookup) lookup(key)?.takeIf { it !is ChargeResult.Failed } else null
            val attempt = if (recorded != null) {
                Attempt(number, key, startedAt, recorded, AttemptSource.LOOKUP)
            } else {
                val attemptRequest = if (key == request.idempotencyKey) request else request.copy(idempotencyKey = key)
                Attempt(number, key, startedAt, charge(attemptRequest), AttemptSource.CHARGE)
            }
            history = history.plus(attempt)

            val decision = decide(history)
            observer.emitSafely(PaymentEvent.RetryAttempted(history.baseKey, attempt, decision))
            when (decision) {
                is RetryDecision.Stop -> return stop(history, decision.reason)
                is RetryDecision.Retry -> {
                    if (decision.delay > maxInlineDelay) return schedule(history, decision.delay)
                    wait(decision.delay)
                }
            }
        }
    }

    /** An outcome that ends a resumed run before it attempts anything, or `null` to proceed. */
    fun resumeBlocker(history: RetryHistory): RetryOutcome? {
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

    fun decide(history: RetryHistory): RetryDecision =
        synchronized(randomLock) { policy.decide(history, clock.instant(), random) }

    fun schedule(history: RetryHistory, delay: Duration): RetryOutcome {
        val at = clock.instant().plus(delay)
        return RetryOutcome.Scheduled(checkNotNull(history.lastResult), at, history.scheduled(at))
    }

    fun stop(history: RetryHistory, reason: StopReason): RetryOutcome {
        val stopped = history.stopped(reason)
        return when (val result = checkNotNull(history.lastResult)) {
            is ChargeResult.Approved -> RetryOutcome.Succeeded(result, stopped)
            else -> RetryOutcome.GaveUp(result, reason, stopped)
        }
    }
}
