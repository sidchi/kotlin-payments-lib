package io.github.sidchi.payments.refund

import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.domain.Money
import java.time.Duration
import java.time.Instant

/** Where a reversal stands. */
public enum class ReversalStatus {
    /** Reserved and possibly sent; the amount counts against the refundable balance. */
    PENDING,

    /** Done; the amount is gone from the balance for good. */
    SUCCEEDED,

    /** Refused by the processor; the amount is available again. */
    REJECTED,
}

/** One reversal in the ledger. */
public data class ReversalRecord(
    /** The caller's key. */
    public val idempotencyKey: IdempotencyKey,
    /** Charge being reversed. */
    public val charge: OriginalCharge,
    /** The amount the caller asked for, `null` meaning the remainder. Kept to detect a reused key. */
    public val requested: Money?,
    /** The amount reserved. */
    public val amount: Money,
    /** Void or refund. */
    public val type: ReversalType,
    /** Where it stands. */
    public val status: ReversalStatus,
    /** 1 for the first holder, higher after a takeover. Writes from an older attempt are refused. */
    public val attempt: Int,
    /** Until when the current holder owns this record. */
    public val leaseExpiresAt: Instant,
    /** The processor's id, once [status] is [ReversalStatus.SUCCEEDED]. */
    public val reversalId: String? = null,
    /** Why, once [status] is [ReversalStatus.REJECTED]. */
    public val rejection: RejectionReason? = null,
)

/** How much of a charge is left to give back. */
public data class RefundBalance(
    /** The original charge amount. */
    public val charged: Money,
    /** Successfully voided or refunded. */
    public val reversed: Money,
    /** Reserved by reversals that have no final answer yet. */
    public val pending: Money,
) {
    /** What a new reversal may still take. */
    public val available: Money get() = charged - reversed - pending
}

/** What [RefundLedger.claim] found. */
public sealed interface ClaimResult {
    /** The caller holds [record] and should send it. */
    public data class Claimed(
        /** The reserved reversal. */
        public val record: ReversalRecord,
    ) : ClaimResult

    /** The key already has a final answer. */
    public data class Completed(
        /** The finished reversal. */
        public val record: ReversalRecord,
    ) : ClaimResult

    /** Another caller holds this key. */
    public data class InProgress(
        /** When its lease runs out. */
        public val retryAfter: Instant,
    ) : ClaimResult

    /** The key belongs to a different reversal. */
    public data object KeyReused : ClaimResult

    /** Nothing was reserved. */
    public data class Refused(
        /** Why. */
        public val reason: RejectionReason,
    ) : ClaimResult
}

/**
 * Durable record of reversals, and the guard of the invariant that matters: **for any charge, succeeded plus pending
 * reversals never exceed the amount charged.**
 *
 * [claim] must check the balance and reserve from it as one atomic step per charge, across every instance that shares
 * the ledger. [ReversalPolicy] supplies the rules. The other writes are conditional on the caller's `record`, so a
 * holder whose lease was taken over cannot undo the newer holder's work.
 */
public interface RefundLedger {
    /** Reserves a new reversal, or reports what is already known under its key. */
    public fun claim(request: ReversalRequest, status: SettlementStatus, leaseDuration: Duration): ClaimResult

    /** Changes a pending record's type before it is sent that way; `null` if [record] is no longer current. */
    public fun switchType(record: ReversalRecord, type: ReversalType): ReversalRecord?

    /**
     * Marks the reversal done. A success is a fact about the processor, so it is accepted even from a holder whose
     * lease was taken over, as long as the record is still pending with the same type.
     */
    public fun succeed(record: ReversalRecord, reversalId: String): Boolean

    /** Records a processor refusal and frees the amount; `false` if [record] is no longer current. */
    public fun reject(record: ReversalRecord, reason: RejectionReason): Boolean

    /**
     * Forgets the reversal so its key starts fresh. Only for a **first** attempt that provably did nothing: after a
     * takeover an earlier send may still have happened, so `false` is returned and the reservation stays.
     */
    public fun release(record: ReversalRecord): Boolean

    /** The record under [idempotencyKey], or `null`. */
    public fun find(idempotencyKey: IdempotencyKey): ReversalRecord?

    /** The balance of [charge]; the full amount if the ledger has never seen it. */
    public fun balance(charge: OriginalCharge): RefundBalance
}
