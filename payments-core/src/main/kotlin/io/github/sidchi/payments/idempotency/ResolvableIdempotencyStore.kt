package io.github.sidchi.payments.idempotency

import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.IdempotencyKey

/**
 * An [IdempotencyStore] that can also record a processor's decision learned **without holding the lease**, for
 * example from a webhook that arrives after the charge call timed out.
 *
 * Kept separate from [IdempotencyStore] so existing store implementations keep compiling.
 */
public interface ResolvableIdempotencyStore : IdempotencyStore {
    /**
     * Completes [key] with [result] if it is still in progress, whether or not its lease is live. Atomic per key, and
     * first writer wins: a completed record is never overwritten.
     *
     * A live holder is not a reason to wait, because [result] is the processor's own decision. That holder's later
     * [IdempotencyStore.complete] throws [LeaseLostException] and its [IdempotencyStore.release] returns `false`.
     *
     * The caller vouches that [result] decides the **whole key**. A decline from one processor does not if the same
     * key may still be charged at another; see [io.github.sidchi.payments.webhook.WebhookHandler].
     *
     * @throws IllegalArgumentException if [result] is for a different key or is a [ChargeResult.Failed].
     */
    public fun resolve(key: IdempotencyKey, result: ChargeResult): Resolution
}

/** What [ResolvableIdempotencyStore.resolve] did. */
public sealed interface Resolution {
    /** The key was in progress and now holds the given result. */
    public data object Resolved : Resolution

    /** The key already had a final result, which was left as it was. */
    public data class AlreadyCompleted(
        /** The result on record. */
        public val stored: ChargeResult,
    ) : Resolution

    /** The store has no record of the key: never acquired, released, or purged. Nothing was written. */
    public data object UnknownKey : Resolution
}
