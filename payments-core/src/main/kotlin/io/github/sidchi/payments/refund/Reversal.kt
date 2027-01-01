package io.github.sidchi.payments.refund

import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.domain.Money
import io.github.sidchi.payments.gateway.ProcessorId

/** The approved charge a reversal gives money back from. */
public data class OriginalCharge(
    /** Processor connection that took the charge; only it can reverse it. */
    public val processorId: ProcessorId,
    /** The processor's charge id. */
    public val chargeId: String,
    /** Amount that was charged, in the presentment currency. */
    public val amount: Money,
) {
    init {
        require(chargeId.isNotBlank()) { "chargeId must not be blank" }
        require(amount.isPositive) { "Charged amount must be positive, was $amount" }
    }

    /** Factories. */
    public companion object {
        /** The charge behind an approval from [processorId]. */
        public fun of(processorId: ProcessorId, approval: ChargeResult.Approved): OriginalCharge =
            OriginalCharge(processorId, approval.chargeId, approval.amount)
    }
}

/**
 * A request to give money back from [charge].
 *
 * The caller says how much, not how: [RefundService] decides between a void and a refund. Retrying means re-sending the
 * same request under the same [idempotencyKey].
 */
public data class ReversalRequest(
    /** Deduplicates retries of this reversal, e.g. `"cancel_8841:refund"`. */
    public val idempotencyKey: IdempotencyKey,
    /** The charge to reverse. */
    public val charge: OriginalCharge,
    /**
     * Amount to give back, or `null` for everything still refundable. With `null`, the amount is fixed when the
     * request is first accepted, so a retry never picks up a different remainder.
     */
    public val amount: Money? = null,
) {
    init {
        require(amount == null || amount.isPositive) { "Reversal amount must be positive, was $amount" }
        require(amount == null || amount.currency == charge.amount.currency) {
            "Reversal currency ${amount?.currency} must match the charge currency ${charge.amount.currency}"
        }
    }
}

/** How money is given back. */
public enum class ReversalType {
    /** Cancels a whole charge before it settles, so nothing ever reaches the customer's statement. */
    VOID,

    /** Sends money back after settlement, in full or in part. */
    REFUND,
}

/** Whether the processor has settled a charge. It only ever moves from [UNSETTLED] to [SETTLED]. */
public enum class SettlementStatus {
    /** Authorized but not yet in a settlement batch: can be voided. */
    UNSETTLED,

    /** In a closed settlement batch: can only be refunded. */
    SETTLED,

    /** The processor could not say. */
    UNKNOWN,
}

/** Why a reversal was refused. Nothing moved. */
public enum class RejectionReason {
    /** More than is left to refund, counting reversals that are still in flight. */
    EXCEEDS_BALANCE,

    /** A partial refund of a charge that has not settled; try again after settlement. */
    NOT_SETTLED,

    /** A void that arrived after the charge settled. */
    ALREADY_SETTLED,

    /** The processor did not report a settlement status, so void and refund cannot be told apart; try again. */
    SETTLEMENT_UNKNOWN,

    /** The charge id was first seen with a different amount. */
    CHARGE_MISMATCH,

    /** The processor refused the reversal. */
    REFUSED,
}
