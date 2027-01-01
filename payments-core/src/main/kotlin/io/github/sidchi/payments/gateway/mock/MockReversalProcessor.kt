package io.github.sidchi.payments.gateway.mock

import io.github.sidchi.payments.domain.FailureReason
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.domain.Money
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.refund.OriginalCharge
import io.github.sidchi.payments.refund.RejectionReason
import io.github.sidchi.payments.refund.ReversalCommand
import io.github.sidchi.payments.refund.ReversalGateway
import io.github.sidchi.payments.refund.ReversalResult
import io.github.sidchi.payments.refund.ReversalType
import io.github.sidchi.payments.refund.SettlementStatus

/**
 * The refund side of a fake processor. It enforces its own rules (idempotency by key, void only before settlement,
 * never more back than was charged), and tests script lost or refused requests with [failNext]. Thread-safe.
 */
public class MockReversalProcessor(
    override val processorId: ProcessorId,
) : ReversalGateway {
    private val charges = HashMap<String, MockCharge>()
    private val succeeded = HashMap<IdempotencyKey, Pair<ReversalCommand, ReversalResult.Succeeded>>()
    private val scripted = ArrayDeque<Pair<FailureReason, Boolean>>()
    private var sequence = 0

    /** Makes [charge] known to the processor, unsettled. */
    @Synchronized
    public fun register(charge: OriginalCharge) {
        charges.putIfAbsent(charge.chargeId, MockCharge(charge.amount))
    }

    /** Closes the settlement batch holding [chargeId]. */
    @Synchronized
    public fun settle(chargeId: String) {
        requireNotNull(charges[chargeId]) { "Unknown charge '$chargeId'" }.settled = true
    }

    /**
     * Fails the next void or refund with [reason]. With [processed] the processor still does the work first, as when a
     * response is lost. Calls queue up.
     */
    @Synchronized
    public fun failNext(reason: FailureReason, processed: Boolean = false) {
        scripted.addLast(reason to processed)
    }

    /** What has actually been given back on [chargeId]. */
    @Synchronized
    public fun reversed(chargeId: String): Money =
        requireNotNull(charges[chargeId]) { "Unknown charge '$chargeId'" }.reversed

    @Synchronized
    override fun settlementStatus(chargeId: String): SettlementStatus = when (charges[chargeId]?.settled) {
        true -> SettlementStatus.SETTLED
        false -> SettlementStatus.UNSETTLED
        null -> SettlementStatus.UNKNOWN
    }

    override fun void(command: ReversalCommand): ReversalResult = handle(ReversalType.VOID, command)

    override fun refund(command: ReversalCommand): ReversalResult = handle(ReversalType.REFUND, command)

    @Synchronized
    override fun lookupReversal(idempotencyKey: IdempotencyKey): ReversalResult.Succeeded? =
        succeeded[idempotencyKey]?.second

    @Synchronized
    private fun handle(type: ReversalType, command: ReversalCommand): ReversalResult {
        val fault = scripted.removeFirstOrNull()
        val answer = if (fault == null || fault.second) apply(type, command) else null
        return if (fault != null) ReversalResult.Failed(fault.first) else checkNotNull(answer)
    }

    private fun apply(type: ReversalType, command: ReversalCommand): ReversalResult {
        succeeded[command.idempotencyKey]?.let { (original, result) ->
            return if (original == command) result else ReversalResult.Failed(FailureReason.INVALID_REQUEST)
        }
        val charge = charges[command.chargeId]
        val refusal = charge?.refusal(type, command.amount) ?: RejectionReason.REFUSED.takeIf { charge == null }
        return if (refusal != null) {
            ReversalResult.Rejected(refusal)
        } else {
            checkNotNull(charge).reversed += command.amount
            val prefix = if (type == ReversalType.VOID) "void_" else "re_"
            ReversalResult.Succeeded(prefix + ++sequence)
                .also { succeeded[command.idempotencyKey] = command to it }
        }
    }
}

private class MockCharge(val amount: Money) {
    var settled = false
    var reversed: Money = Money.zero(amount.currency)

    fun refusal(type: ReversalType, requested: Money): RejectionReason? = when {
        type == ReversalType.VOID && settled -> RejectionReason.ALREADY_SETTLED
        type == ReversalType.REFUND && !settled -> RejectionReason.NOT_SETTLED
        requested > amount - reversed -> RejectionReason.EXCEEDS_BALANCE
        type == ReversalType.VOID && requested != amount -> RejectionReason.REFUSED
        else -> null
    }
}
