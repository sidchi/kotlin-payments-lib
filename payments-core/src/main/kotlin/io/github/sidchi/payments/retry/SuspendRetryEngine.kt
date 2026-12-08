package io.github.sidchi.payments.retry

import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.gateway.SuspendPaymentGateway
import io.github.sidchi.payments.observability.PaymentObserver
import kotlinx.coroutines.delay
import java.time.Clock
import java.time.Duration
import kotlin.random.Random
import kotlin.time.toKotlinDuration

/**
 * The coroutine twin of [RetryEngine]: same policy, same key generations, same lookup-before-resend (it runs the
 * very same loop), but the gateway calls suspend and in-process backoff is a [delay] instead of a sleeping thread.
 * Thousands of runs backing off at once then cost no threads.
 *
 * ### Cancellation
 *
 * A run can be cancelled during a backoff [delay] or a lookup. An in-flight charge is not abandoned (see
 * [SuspendPaymentGateway]); the cancellation takes effect at the next suspension point. Cancelling never risks a
 * double charge: attempt keys derive from the [RetryHistory] the caller persisted, so a later [execute] with that
 * history re-sends under the same key (which the processor replays) or looks the unknown outcome up first.
 *
 * Under `kotlinx-coroutines-test`, [delay] runs on virtual time, so tests of long backoffs finish instantly; [clock]
 * still drives the policy's window and the attempts' timestamps.
 *
 * @param random source of jitter; pass a seeded instance for reproducible tests.
 * @param observer receives retry events for logs and metrics; it can't change an outcome.
 */
public class SuspendRetryEngine(
    private val gateway: SuspendPaymentGateway,
    policy: RetryPolicy = RetryPolicy(),
    clock: Clock = Clock.systemUTC(),
    /** Longest delay waited out in-process; anything longer is returned as [RetryOutcome.Scheduled]. */
    public val maxInlineDelay: Duration = RetryEngine.DEFAULT_MAX_INLINE_DELAY,
    random: Random = Random.Default,
    observer: PaymentObserver = PaymentObserver.NONE,
) {
    private val loop = RetryLoop(policy, clock, maxInlineDelay, random, observer)

    /**
     * Attempts [request] (whose key is the run's base key), retrying until it is approved, the policy gives up, or the
     * next retry is further away than [maxInlineDelay]. Pass the [RetryOutcome.history] of a [RetryOutcome.Scheduled]
     * outcome to resume that run.
     */
    public suspend fun execute(
        request: ChargeRequest,
        history: RetryHistory = RetryHistory.start(request.idempotencyKey),
    ): RetryOutcome = loop.execute(
        request,
        history,
        lookup = { gateway.lookup(it) },
        charge = { gateway.charge(it) },
        wait = { delay(it.toKotlinDuration()) },
    )
}
