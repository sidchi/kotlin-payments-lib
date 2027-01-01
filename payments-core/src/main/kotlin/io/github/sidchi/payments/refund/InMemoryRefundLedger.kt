package io.github.sidchi.payments.refund

import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.domain.Money
import io.github.sidchi.payments.gateway.ProcessorId
import java.time.Clock
import java.time.Duration

/**
 * [RefundLedger] held in memory, for tests and single-instance services. Every operation runs under one lock, which is
 * enough because none of them does I/O. Instances do not share balances: with more than one, use a database ledger.
 */
public class InMemoryRefundLedger(
    private val clock: Clock = Clock.systemUTC(),
) : RefundLedger {
    private val records = HashMap<IdempotencyKey, ReversalRecord>()
    private val charged = HashMap<Pair<ProcessorId, String>, Money>()

    @Synchronized
    override fun claim(request: ReversalRequest, status: SettlementStatus, leaseDuration: Duration): ClaimResult {
        val now = clock.instant()
        val leaseExpiresAt = now.plus(leaseDuration)
        val existing = records[request.idempotencyKey]
        return if (existing != null) {
            ReversalPolicy.revisit(existing, request, now, leaseExpiresAt)
                .also { if (it is ClaimResult.Claimed) records[request.idempotencyKey] = it.record }
        } else {
            reserve(request, status) { plan ->
                ReversalRecord(
                    idempotencyKey = request.idempotencyKey,
                    charge = request.charge,
                    requested = request.amount,
                    amount = plan.amount,
                    type = plan.type,
                    status = ReversalStatus.PENDING,
                    attempt = 1,
                    leaseExpiresAt = leaseExpiresAt,
                )
            }
        }
    }

    @Synchronized
    override fun switchType(record: ReversalRecord, type: ReversalType): ReversalRecord? =
        current(record)?.copy(type = type)?.also { records[it.idempotencyKey] = it }

    @Synchronized
    override fun succeed(record: ReversalRecord, reversalId: String): Boolean {
        val stored = records[record.idempotencyKey]
        val accepted = stored != null && stored.status == ReversalStatus.PENDING && stored.type == record.type
        if (accepted) {
            records[record.idempotencyKey] =
                checkNotNull(stored).copy(status = ReversalStatus.SUCCEEDED, reversalId = reversalId)
        }
        return accepted
    }

    @Synchronized
    override fun reject(record: ReversalRecord, reason: RejectionReason): Boolean {
        val stored = current(record)
        if (stored != null) {
            records[record.idempotencyKey] = stored.copy(status = ReversalStatus.REJECTED, rejection = reason)
        }
        return stored != null
    }

    @Synchronized
    override fun release(record: ReversalRecord): Boolean {
        val releasable = current(record)?.attempt == 1
        if (releasable) records.remove(record.idempotencyKey)
        return releasable
    }

    @Synchronized
    override fun find(idempotencyKey: IdempotencyKey): ReversalRecord? = records[idempotencyKey]

    @Synchronized
    override fun balance(charge: OriginalCharge): RefundBalance {
        val mine = records.values.filter {
            it.charge.processorId == charge.processorId && it.charge.chargeId == charge.chargeId
        }
        fun total(status: ReversalStatus): Money =
            mine.filter { it.status == status }.fold(Money.zero(charge.amount.currency)) { sum, r -> sum + r.amount }
        return RefundBalance(charge.amount, total(ReversalStatus.SUCCEEDED), total(ReversalStatus.PENDING))
    }

    /** The stored record, if [record]'s holder still owns it. */
    private fun current(record: ReversalRecord): ReversalRecord? = records[record.idempotencyKey]
        ?.takeIf { it.status == ReversalStatus.PENDING && it.attempt == record.attempt }

    private fun reserve(
        request: ReversalRequest,
        status: SettlementStatus,
        newRecord: (ReversalPlan.Reverse) -> ReversalRecord,
    ): ClaimResult {
        val charge = request.charge
        // The first amount seen for a charge is the one its balance is kept against.
        val known = charged.getOrPut(charge.processorId to charge.chargeId) { charge.amount }
        if (known != charge.amount) return ClaimResult.Refused(RejectionReason.CHARGE_MISMATCH)
        val balance = balance(charge)
        return when (val plan = ReversalPolicy.plan(request, balance.reversed + balance.pending, status)) {
            is ReversalPlan.Refuse -> ClaimResult.Refused(plan.reason)
            is ReversalPlan.Reverse -> {
                val record = newRecord(plan)
                records[record.idempotencyKey] = record
                ClaimResult.Claimed(record)
            }
        }
    }
}
