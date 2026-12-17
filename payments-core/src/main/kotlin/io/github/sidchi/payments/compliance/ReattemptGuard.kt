package io.github.sidchi.payments.compliance

import io.github.sidchi.payments.domain.ChargeInitiator
import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.DeclineReason
import io.github.sidchi.payments.domain.FailureReason
import io.github.sidchi.payments.gateway.PaymentGateway
import java.time.Clock

/**
 * A [PaymentGateway] decorator that enforces card-network reattempt limits.
 *
 * [io.github.sidchi.payments.retry.RetryPolicy] bounds one retry *run*. Network limits apply to the *card*: two
 * subscriptions on the same card, or next month's renewal after this month's dunning gave up, spend the same
 * allowance. The guard closes that gap by admitting every merchant-initiated charge through an [AttemptLedger] shared
 * by all runs.
 *
 * Wrap each processor connection, **below** any [io.github.sidchi.payments.routing.ProcessorRouter], so that a cascade
 * to a second processor is counted as the second attempt it is:
 *
 * ```kotlin
 * val ledger = InMemoryAttemptLedger()
 * val router = ProcessorRouter(listOf(meridian, tessera).map { it.withReattemptGuard(ledger) })
 * val engine = RetryEngine(router, RetryPolicy())
 * ```
 *
 * | Result of the send | Ledger |
 * |---|---|
 * | approved | stops counting |
 * | declined, reason in [neverRetry] | counts, and locks the credential |
 * | any other decline | counts |
 * | timeout, dropped connection, or an exception | counts: the issuer may have seen it |
 * | 503, 429, invalid request | slot returned: the issuer never saw it |
 *
 * A charge that isn't admitted is not sent and returns `Failed(REATTEMPT_BLOCKED)`, which retry policies treat as
 * terminal and which [io.github.sidchi.payments.idempotency.IdempotentChargeExecutor] does not store, so the same key
 * can run once the window has moved on. Customer-initiated charges (the cardholder is on-session, deciding to try
 * again) and lookups pass through untouched.
 */
public class ReattemptGuard(
    private val delegate: PaymentGateway,
    private val ledger: AttemptLedger,
    private val limits: ReattemptLimits = ReattemptLimits.SAMPLE,
    neverRetry: Set<DeclineReason.Hard> = DEFAULT_NEVER_RETRY,
    private val clock: Clock = Clock.systemUTC(),
) : PaymentGateway by delegate {
    /** Decline reasons that lock the credential against further merchant-initiated attempts. */
    public val neverRetry: Set<DeclineReason.Hard> = neverRetry.toSet()

    /** Sends [request] to the wrapped processor if the ledger admits it. */
    override fun charge(request: ChargeRequest): ChargeResult {
        if (request.initiator == ChargeInitiator.CUSTOMER) return delegate.charge(request)

        val credential = CredentialId.of(request.paymentMethod)
        val attempt = AttemptId(delegate.processorId, request.idempotencyKey)
        val admission = ledger.admit(credential, attempt, limits.limitsFor(request.paymentMethod), clock.instant())
        return when (admission) {
            is Admission.Granted -> send(request, credential, attempt)
            is Admission.LimitReached ->
                blocked(request, "reattempt limit reached; next attempt allowed at ${admission.retryAt}")
            is Admission.Locked -> blocked(request, "credential locked by an earlier ${admission.reason} decline")
        }
    }

    private fun send(request: ChargeRequest, credential: CredentialId, attempt: AttemptId): ChargeResult {
        // Counted unless the call returns something better: an exception may have been thrown after the send.
        var settlement: Settlement = Settlement.Counted
        try {
            return delegate.charge(request).also { settlement = settlementFor(it) }
        } finally {
            ledger.settle(credential, attempt, settlement)
        }
    }

    private fun settlementFor(result: ChargeResult): Settlement = when (result) {
        is ChargeResult.Approved -> Settlement.Approved
        is ChargeResult.Declined -> {
            val reason = result.decline.reason
            if (reason is DeclineReason.Hard && reason in neverRetry) {
                Settlement.NeverRetry(reason)
            } else {
                Settlement.Counted
            }
        }
        is ChargeResult.Failed -> if (result.reason.outcomeKnown) Settlement.NotSent else Settlement.Counted
    }

    private fun blocked(request: ChargeRequest, detail: String): ChargeResult.Failed =
        ChargeResult.Failed(request.idempotencyKey, FailureReason.REATTEMPT_BLOCKED, "$processorId: $detail")

    /** Defaults. */
    public companion object {
        /**
         * Hard declines that say this credential must not be tried again. Left out on purpose:
         * [DeclineReason.ExpiredCard], because Account Updater can refresh the expiry under the same token, and
         * [DeclineReason.Unknown], because a code missing from a mapper shouldn't permanently lock a good card.
         */
        public val DEFAULT_NEVER_RETRY: Set<DeclineReason.Hard> = setOf(
            DeclineReason.InvalidCardNumber,
            DeclineReason.AccountClosed,
            DeclineReason.LostCard,
            DeclineReason.StolenCard,
            DeclineReason.PickUpCard,
            DeclineReason.SuspectedFraud,
            DeclineReason.TransactionNotPermitted,
            DeclineReason.RevokedAuthorization,
        )
    }
}

/** Wraps this processor connection in a [ReattemptGuard] backed by [ledger]. */
public fun PaymentGateway.withReattemptGuard(
    ledger: AttemptLedger,
    limits: ReattemptLimits = ReattemptLimits.SAMPLE,
    clock: Clock = Clock.systemUTC(),
): PaymentGateway = ReattemptGuard(this, ledger, limits, clock = clock)
