package io.github.sidchi.payments.refund

import io.github.sidchi.payments.domain.FailureReason
import io.github.sidchi.payments.domain.IdempotencyKey
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant

/** What [RefundService.reverse] did. */
public sealed interface ReversalOutcome {
    /** The money was given back, by this call or, if [replayed], by an earlier one. */
    public data class Succeeded(
        /** The finished reversal, including whether it was a void or a refund. */
        public val record: ReversalRecord,
        /** True when the processor was not called. */
        public val replayed: Boolean,
    ) : ReversalOutcome

    /** Refused; nothing moved. */
    public data class Rejected(
        /** Why. */
        public val reason: RejectionReason,
    ) : ReversalOutcome

    /** The processor certainly did nothing and the reservation was returned; retry whenever you like. */
    public data class NotAttempted(
        /** What went wrong. */
        public val reason: FailureReason,
    ) : ReversalOutcome

    /**
     * It is not known whether the money moved. The amount stays reserved: call again with the **same** request, after
     * [ReversalRecord.leaseExpiresAt], to resolve it.
     */
    public data class Unresolved(
        /** The pending reversal. */
        public val record: ReversalRecord,
    ) : ReversalOutcome

    /** Another caller is working on this key. */
    public data class InProgress(
        /** When its lease runs out. */
        public val retryAfter: Instant,
    ) : ReversalOutcome

    /** The key was already used for a different reversal. */
    public data object KeyReused : ReversalOutcome
}

/**
 * Gives money back safely: idempotent per key, never more than was charged, as a void while that is still possible and
 * as a refund afterwards.
 *
 * Every reversal is reserved in the [RefundLedger] **before** it is sent, so concurrent partial refunds cannot
 * together exceed the charge, and an unknown outcome keeps its amount reserved until it is resolved.
 *
 * ```kotlin
 * val service = RefundService(listOf(meridianRefunds), ledger)
 * val charge = OriginalCharge.of(meridian.processorId, approval)
 * service.reverse(ReversalRequest(IdempotencyKey("cancel_8841"), charge))
 * ```
 *
 * @param gateways one per processor connection that charges may need to be reversed on.
 * @param leaseDuration how long one caller owns a key; must comfortably exceed the processor timeout.
 */
public class RefundService(
    gateways: List<ReversalGateway>,
    private val ledger: RefundLedger,
    private val leaseDuration: Duration = DEFAULT_LEASE_DURATION,
) {
    private val gateways = gateways.associateBy { it.processorId }

    init {
        require(this.gateways.size == gateways.size) { "Each processor may have only one reversal gateway" }
        require(!leaseDuration.isNegative && !leaseDuration.isZero) { "Lease duration must be positive" }
    }

    /**
     * Reverses [request] once. Safe to call again with the same request after any outcome or exception.
     *
     * An exception from the gateway or ledger propagates and leaves the amount reserved, which is the safe direction.
     */
    public fun reverse(request: ReversalRequest): ReversalOutcome {
        val processorId = request.charge.processorId
        val gateway = requireNotNull(gateways[processorId]) { "No reversal gateway for processor '$processorId'" }
        val status = gateway.settlementStatus(request.charge.chargeId)
        return when (val claim = ledger.claim(request, status, leaseDuration)) {
            is ClaimResult.Claimed -> send(gateway, claim.record)
            is ClaimResult.Completed -> replay(claim.record)
            is ClaimResult.InProgress -> ReversalOutcome.InProgress(claim.retryAfter)
            ClaimResult.KeyReused -> ReversalOutcome.KeyReused
            is ClaimResult.Refused -> ReversalOutcome.Rejected(claim.reason)
        }
    }

    private fun replay(record: ReversalRecord): ReversalOutcome = if (record.status == ReversalStatus.SUCCEEDED) {
        ReversalOutcome.Succeeded(record, replayed = true)
    } else {
        ReversalOutcome.Rejected(checkNotNull(record.rejection) { "Rejected record without a reason: $record" })
    }

    private fun send(gateway: ReversalGateway, record: ReversalRecord): ReversalOutcome {
        val key = processorKey(record.idempotencyKey, record.type)
        val command = ReversalCommand(key, record.charge.chargeId, record.amount)
        // After a takeover an earlier send may have got through: ask before sending again.
        val result = (if (record.attempt > 1) gateway.lookupReversal(key) else null)
            ?: when (record.type) {
                ReversalType.VOID -> gateway.void(command)
                ReversalType.REFUND -> gateway.refund(command)
            }
        return when (result) {
            is ReversalResult.Succeeded -> {
                ledger.succeed(record, result.reversalId)
                val done = record.copy(status = ReversalStatus.SUCCEEDED, reversalId = result.reversalId)
                ReversalOutcome.Succeeded(done, replayed = false)
            }
            is ReversalResult.Rejected -> rejected(gateway, record, result.reason)
            is ReversalResult.Failed -> if (result.reason.outcomeKnown && ledger.release(record)) {
                ReversalOutcome.NotAttempted(result.reason)
            } else {
                ReversalOutcome.Unresolved(record)
            }
        }
    }

    private fun rejected(gateway: ReversalGateway, record: ReversalRecord, reason: RejectionReason): ReversalOutcome {
        val voidTooLate = record.type == ReversalType.VOID && reason == RejectionReason.ALREADY_SETTLED
        // "Not settled" can stop being true, so a send still in flight could yet succeed: never final, and only a
        // first attempt may give its reservation back.
        val settled = when {
            voidTooLate -> false
            reason == RejectionReason.NOT_SETTLED -> ledger.release(record)
            else -> ledger.reject(record, reason)
        }
        return when {
            // The batch closed between the status check and the void. Settlement is one-way, so the void can no
            // longer happen and a refund cannot double it. The new type is stored before it is sent.
            voidTooLate -> ledger.switchType(record, ReversalType.REFUND)
                ?.let { send(gateway, it) }
                ?: ReversalOutcome.Unresolved(record)
            settled -> ReversalOutcome.Rejected(reason)
            else -> ReversalOutcome.Unresolved(record)
        }
    }

    /** Defaults and key derivation. */
    public companion object {
        /** Default lease on a key. */
        public val DEFAULT_LEASE_DURATION: Duration = Duration.ofSeconds(60)

        /**
         * The key sent to the processor for [key]: suffixed by [type], so a void that was refused and the refund that
         * replaces it are different operations there. Keys too long to suffix are hashed first.
         */
        public fun processorKey(key: IdempotencyKey, type: ReversalType): IdempotencyKey {
            val suffix = ":" + type.name.lowercase()
            val base = if (key.value.length + suffix.length <= IdempotencyKey.MAX_LENGTH) key.value else sha256(key)
            return IdempotencyKey(base + suffix)
        }

        private fun sha256(key: IdempotencyKey): String = MessageDigest.getInstance("SHA-256")
            .digest(key.value.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }
}
