package io.github.sidchi.payments.refund

import io.github.sidchi.payments.domain.Money
import java.time.Instant

/**
 * The decisions every [RefundLedger] makes, kept in one place so that the in-memory and database ledgers cannot drift
 * apart. Ledgers supply atomicity and storage; this supplies the rules.
 */
public object ReversalPolicy {
    /**
     * Decides what a new request turns into, given that [committed] of the charge is already reversed or reserved.
     *
     * An unsettled charge can only be voided, and a void cancels all of it: so it is chosen only when the request
     * covers the whole charge and nothing else holds any of it.
     */
    public fun plan(request: ReversalRequest, committed: Money, status: SettlementStatus): ReversalPlan {
        val charged = request.charge.amount
        val available = charged - committed
        val amount = request.amount ?: available
        return when {
            !amount.isPositive || amount > available -> ReversalPlan.Refuse(RejectionReason.EXCEEDS_BALANCE)
            status == SettlementStatus.UNKNOWN -> ReversalPlan.Refuse(RejectionReason.SETTLEMENT_UNKNOWN)
            status == SettlementStatus.SETTLED -> ReversalPlan.Reverse(ReversalType.REFUND, amount)
            committed.isZero && amount == charged -> ReversalPlan.Reverse(ReversalType.VOID, amount)
            else -> ReversalPlan.Refuse(RejectionReason.NOT_SETTLED)
        }
    }

    /**
     * What a request means when its key is already in the ledger as [record]. A result of
     * [ClaimResult.Claimed] is a takeover: the ledger must store the returned record before handing it out.
     */
    public fun revisit(
        record: ReversalRecord,
        request: ReversalRequest,
        now: Instant,
        leaseExpiresAt: Instant,
    ): ClaimResult = when {
        record.charge != request.charge || record.requested != request.amount -> ClaimResult.KeyReused
        record.status != ReversalStatus.PENDING -> ClaimResult.Completed(record)
        record.leaseExpiresAt > now -> ClaimResult.InProgress(record.leaseExpiresAt)
        else -> ClaimResult.Claimed(record.copy(attempt = record.attempt + 1, leaseExpiresAt = leaseExpiresAt))
    }
}

/** What [ReversalPolicy.plan] decided. */
public sealed interface ReversalPlan {
    /** Reserve [amount] and send it as [type]. */
    public data class Reverse(
        /** Void or refund. */
        public val type: ReversalType,
        /** Amount to reserve. */
        public val amount: Money,
    ) : ReversalPlan

    /** Reserve nothing. */
    public data class Refuse(
        /** Why. */
        public val reason: RejectionReason,
    ) : ReversalPlan
}
