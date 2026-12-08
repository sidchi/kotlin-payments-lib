package io.github.sidchi.payments.retry

import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.gateway.PaymentGateway
import io.github.sidchi.payments.observability.PaymentObserver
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
 * Every attempt is reported to [observer] as a [io.github.sidchi.payments.observability.PaymentEvent.RetryAttempted],
 * and every [execute] call's outcome as a [io.github.sidchi.payments.observability.PaymentEvent.RetryExecuted].
 * [SuspendRetryEngine] is the coroutine twin of this class; both run the same loop.
 *
 * @param random source of jitter; pass a seeded instance for reproducible tests.
 * @param observer receives retry events for logs and metrics; it can't change an outcome.
 */
// Seven collaborators, all defaulted; a builder would add API surface without making call sites clearer.
@Suppress("LongParameterList")
public class RetryEngine(
    private val gateway: PaymentGateway,
    policy: RetryPolicy = RetryPolicy(),
    clock: Clock = Clock.systemUTC(),
    private val sleeper: Sleeper = Sleeper.REAL,
    /** Longest delay waited out in-process; anything longer is returned as [RetryOutcome.Scheduled]. */
    public val maxInlineDelay: Duration = DEFAULT_MAX_INLINE_DELAY,
    random: Random = Random.Default,
    observer: PaymentObserver = PaymentObserver.NONE,
) {
    private val loop = RetryLoop(policy, clock, maxInlineDelay, random, observer)

    /**
     * Attempts [request] (whose key is the run's base key), retrying until it is approved, the policy gives up, or the
     * next retry is further away than [maxInlineDelay].
     *
     * Pass the [RetryOutcome.history] of a [RetryOutcome.Scheduled] outcome to resume that run.
     */
    public fun execute(
        request: ChargeRequest,
        history: RetryHistory = RetryHistory.start(request.idempotencyKey),
    ): RetryOutcome = loop.execute(
        request,
        history,
        lookup = gateway::lookup,
        charge = gateway::charge,
        wait = sleeper::sleep,
    )

    /** Defaults. */
    public companion object {
        /** Delays up to this long are slept through; longer ones are scheduled. */
        public val DEFAULT_MAX_INLINE_DELAY: Duration = Duration.ofSeconds(10)
    }
}
