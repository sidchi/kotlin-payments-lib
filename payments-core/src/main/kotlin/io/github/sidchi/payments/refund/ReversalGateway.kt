package io.github.sidchi.payments.refund

import io.github.sidchi.payments.domain.FailureReason
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.domain.Money
import io.github.sidchi.payments.gateway.ProcessorId

/** One void or refund as it is sent to a processor. */
public data class ReversalCommand(
    /** Processor-side idempotency key; differs between the void and the refund of one request. */
    public val idempotencyKey: IdempotencyKey,
    /** Charge to reverse. */
    public val chargeId: String,
    /** Amount to give back; the whole charge for a void. */
    public val amount: Money,
)

/** The processor's answer to a [ReversalCommand]. */
public sealed interface ReversalResult {
    /** The money is on its way back. */
    public data class Succeeded(
        /** The processor's id for the void or refund. */
        public val reversalId: String,
    ) : ReversalResult

    /** The processor said no. */
    public data class Rejected(
        /** Why. */
        public val reason: RejectionReason,
    ) : ReversalResult

    /** No answer; [FailureReason.outcomeKnown] says whether the reversal may have happened. */
    public data class Failed(
        /** What went wrong. */
        public val reason: FailureReason,
    ) : ReversalResult
}

/**
 * The refund side of one processor connection. Separate from [io.github.sidchi.payments.gateway.PaymentGateway] so that
 * an adapter which only charges stays valid.
 *
 * Implementations must forward [ReversalCommand.idempotencyKey]: re-sending a command whose response was lost has to
 * resolve to the original reversal, not create a second one. Processor outcomes are returned, not thrown.
 */
public interface ReversalGateway {
    /** Which processor connection this is. */
    public val processorId: ProcessorId

    /** Whether [chargeId] has settled. */
    public fun settlementStatus(chargeId: String): SettlementStatus

    /** Cancels an unsettled charge in full. */
    public fun void(command: ReversalCommand): ReversalResult

    /** Returns part or all of a settled charge. */
    public fun refund(command: ReversalCommand): ReversalResult

    /** The successful reversal recorded under [idempotencyKey], or `null` when the processor has none. */
    public fun lookupReversal(idempotencyKey: IdempotencyKey): ReversalResult.Succeeded?
}
