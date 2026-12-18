package io.github.sidchi.payments.compliance

import io.github.sidchi.payments.domain.DeclineReason
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.domain.PaymentMethod
import io.github.sidchi.payments.gateway.ProcessorId
import java.security.MessageDigest
import java.time.Instant

/**
 * Identifies the credential that attempts are counted against: a SHA-256 of the payment method's token, so a ledger
 * (and whatever database backs one) never holds the token itself.
 */
@JvmInline
public value class CredentialId(
    /** Lower-case hex digest. */
    public val value: String,
) {
    /** Factory. */
    public companion object {
        /** The id of [paymentMethod]'s token. An expiry refresh keeps the token, and so keeps the id. */
        public fun of(paymentMethod: PaymentMethod): CredentialId {
            val digest = MessageDigest.getInstance("SHA-256").digest(paymentMethod.token.toByteArray())
            return CredentialId(digest.joinToString("") { "%02x".format(it) })
        }
    }
}

/**
 * Identifies one attempt as the network sees it. Idempotency keys are unique per processor, so the same key at the
 * same processor is one attempt however many times it is re-sent, and the same key at two processors is two.
 */
public data class AttemptId(
    /** Processor connection the attempt goes to. */
    public val processorId: ProcessorId,
    /** Key it is sent under. */
    public val idempotencyKey: IdempotencyKey,
)

/** Whether an attempt may be sent. */
public sealed interface Admission {
    /** Send it, then report what happened with [AttemptLedger.settle]. */
    public data object Granted : Admission

    /** A rolling-window limit is used up. */
    public data class LimitReached(
        /** Earliest time a new attempt fits every limit, if nothing else is admitted before then. */
        public val retryAt: Instant,
    ) : Admission

    /** The issuer previously gave a never-retry answer for this credential. */
    public data class Locked(
        /** The decline that locked it. */
        public val reason: DeclineReason.Hard,
    ) : Admission
}

/** What an admitted attempt turned out to be. */
public sealed interface Settlement {
    /** The issuer approved: the attempt is not a declined reattempt and stops counting. */
    public data object Approved : Settlement

    /**
     * This send definitely never reached the issuer (503, 429, rejected request). The slot is returned, unless another
     * send under the same [AttemptId] is in flight or already counted.
     */
    public data object NotSent : Settlement

    /** The issuer declined, or may have seen the attempt (timeout, dropped connection). It counts. */
    public data object Counted : Settlement

    /** The issuer declined with a never-retry reason. It counts, and the credential takes no new attempts. */
    public data class NeverRetry(
        /** The decline reason. */
        public val reason: DeclineReason.Hard,
    ) : Settlement
}

/**
 * Per-credential record of charge attempts, used to enforce [ReattemptLimits] across retry runs, subscriptions and
 * processors.
 *
 * ### Contract
 *
 * - [admit] checks the limits **and reserves the slot in one atomic step**. A separate "count, then insert" would let
 *   concurrent renewals on one card all observe the last free slot.
 * - An admitted attempt counts from the moment it is admitted, until a [Settlement] says otherwise. A caller that
 *   crashes before settling therefore leaves the attempt counted: the safe direction.
 * - Admitting an [AttemptId] the ledger already holds is always [Admission.Granted] and reserves nothing new, even at
 *   the limit or on a locked credential. A same-key resend after a timeout is how an unknown outcome gets resolved,
 *   and refusing it would strand a charge that may exist.
 * - Implementations must be thread-safe.
 */
public interface AttemptLedger {
    /** Admits [attempt] on [credential] at [now] if it fits every one of [limits], reserving its slot. */
    public fun admit(
        credential: CredentialId,
        attempt: AttemptId,
        limits: List<AttemptLimit>,
        now: Instant,
    ): Admission

    /** Records how one admitted send of [attempt] ended. Call exactly once per [Admission.Granted]. */
    public fun settle(credential: CredentialId, attempt: AttemptId, settlement: Settlement)
}
