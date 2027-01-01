package io.github.sidchi.payments.idempotency.postgres

import io.github.sidchi.payments.domain.Currency
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.domain.Money
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.refund.ClaimResult
import io.github.sidchi.payments.refund.OriginalCharge
import io.github.sidchi.payments.refund.RefundBalance
import io.github.sidchi.payments.refund.RefundLedger
import io.github.sidchi.payments.refund.RejectionReason
import io.github.sidchi.payments.refund.ReversalPlan
import io.github.sidchi.payments.refund.ReversalPolicy
import io.github.sidchi.payments.refund.ReversalRecord
import io.github.sidchi.payments.refund.ReversalRequest
import io.github.sidchi.payments.refund.ReversalStatus
import io.github.sidchi.payments.refund.ReversalType
import io.github.sidchi.payments.refund.SettlementStatus
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import javax.sql.DataSource

/**
 * [RefundLedger] backed by the tables of [PostgresRefundSchema], shared by every instance of a service.
 *
 * ### How the balance holds across instances
 *
 * [claim] runs in one `READ COMMITTED` transaction that inserts the charge's row if it is new and then locks it with
 * `SELECT ... FOR UPDATE`. Claims on one charge therefore queue up, and each one sums the reversals the previous holder
 * committed before reserving its own. Claims on different charges never wait for each other. A row lock is enough here
 * (unlike the reattempt ledger, which needs an advisory lock) because there is always a row to lock.
 *
 * The other writes are single conditional `UPDATE`s, so no transaction is ever open across a processor call. Each can
 * only free or finalize an amount, so running one beside a claim cannot overdraw a charge.
 *
 * Time comes from [clock] (the hosts need synchronized clocks), truncated to microseconds.
 */
public class PostgresRefundLedger(
    private val dataSource: DataSource,
    private val clock: Clock = Clock.systemUTC(),
) : RefundLedger {
    override fun claim(request: ReversalRequest, status: SettlementStatus, leaseDuration: Duration): ClaimResult {
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val leaseExpiresAt = now.plus(leaseDuration).truncatedTo(ChronoUnit.MICROS)
        return inTransaction { connection ->
            val rows = ReversalRows(connection)
            var existing = rows.findForUpdate(request.idempotencyKey)
            var firstAmount = request.charge.amount
            if (existing == null) {
                firstAmount = rows.lockCharge(request.charge)
                // Look again: a claim with this key may have committed while we waited for the charge.
                existing = rows.findForUpdate(request.idempotencyKey)
            }
            when {
                existing != null -> ReversalPolicy.revisit(existing, request, now, leaseExpiresAt)
                    .also { if (it is ClaimResult.Claimed) rows.takeOver(it.record) }
                firstAmount != request.charge.amount -> ClaimResult.Refused(RejectionReason.CHARGE_MISMATCH)
                else -> rows.reserve(request, status, leaseExpiresAt)
            }
        }
    }

    override fun switchType(record: ReversalRecord, type: ReversalType): ReversalRecord? {
        val changed = update(ReversalSql.SWITCH_SQL, type.name, record.idempotencyKey.value, record.attempt)
        return if (changed) record.copy(type = type) else null
    }

    override fun succeed(record: ReversalRecord, reversalId: String): Boolean =
        update(ReversalSql.SUCCEED_SQL, reversalId, record.idempotencyKey.value, record.type.name)

    override fun reject(record: ReversalRecord, reason: RejectionReason): Boolean =
        update(ReversalSql.REJECT_SQL, reason.name, record.idempotencyKey.value, record.attempt)

    override fun release(record: ReversalRecord): Boolean =
        record.attempt == 1 && update(ReversalSql.RELEASE_SQL, record.idempotencyKey.value)

    override fun find(idempotencyKey: IdempotencyKey): ReversalRecord? =
        dataSource.connection.use { ReversalRows(it).find(idempotencyKey) }

    override fun balance(charge: OriginalCharge): RefundBalance =
        dataSource.connection.use { ReversalRows(it).balance(charge) }

    private fun update(sql: String, vararg params: Any): Boolean = dataSource.connection.use { connection ->
        connection.prepareStatement(sql).use { st ->
            params.forEachIndexed { i, value -> st.setObject(i + 1, value) }
            st.executeUpdate() == 1
        }
    }

    private fun <T> inTransaction(block: (Connection) -> T): T = dataSource.connection.use { connection ->
        connection.autoCommit = false
        connection.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
        var committed = false
        try {
            val result = block(connection)
            connection.commit()
            committed = true
            result
        } finally {
            if (!committed) runCatching { connection.rollback() }
            connection.autoCommit = true
        }
    }
}

/** Reads and writes on one connection. */
private class ReversalRows(private val connection: Connection) {
    fun find(key: IdempotencyKey): ReversalRecord? = select(ReversalSql.SELECT_SQL, key)

    fun findForUpdate(key: IdempotencyKey): ReversalRecord? = select(ReversalSql.SELECT_FOR_UPDATE_SQL, key)

    fun takeOver(record: ReversalRecord) {
        prepare(ReversalSql.TAKE_OVER_SQL) { st ->
            st.bind(record.attempt, record.leaseExpiresAt.toTimestamptz(), record.idempotencyKey.value)
            st.executeUpdate()
        }
    }

    fun reserve(request: ReversalRequest, status: SettlementStatus, leaseExpiresAt: Instant): ClaimResult {
        val charge = request.charge
        val balance = balance(charge)
        return when (val plan = ReversalPolicy.plan(request, balance.reversed + balance.pending, status)) {
            is ReversalPlan.Refuse -> ClaimResult.Refused(plan.reason)
            is ReversalPlan.Reverse -> {
                val record = ReversalRecord(
                    idempotencyKey = request.idempotencyKey,
                    charge = charge,
                    requested = request.amount,
                    amount = plan.amount,
                    type = plan.type,
                    status = ReversalStatus.PENDING,
                    attempt = 1,
                    leaseExpiresAt = leaseExpiresAt,
                )
                // No row means another transaction took this key for a different charge since we looked.
                if (insert(record)) ClaimResult.Claimed(record) else ClaimResult.KeyReused
            }
        }
    }

    fun balance(charge: OriginalCharge): RefundBalance = prepare(ReversalSql.TOTALS_SQL) { st ->
        st.bind(charge.processorId.value, charge.chargeId)
        st.executeQuery().use { rs ->
            rs.next()
            val currency = charge.amount.currency
            RefundBalance(
                charged = charge.amount,
                reversed = Money(rs.getLong("reversed"), currency),
                pending = Money(rs.getLong("pending"), currency),
            )
        }
    }

    /** Inserts the charge if new, locks its row and returns the amount it was first seen with. */
    fun lockCharge(charge: OriginalCharge): Money {
        prepare(ReversalSql.INSERT_CHARGE_SQL) { st ->
            st.bind(
                charge.processorId.value,
                charge.chargeId,
                charge.amount.amountMinor,
                charge.amount.currency.code,
            )
            st.executeUpdate()
        }
        return prepare(ReversalSql.LOCK_CHARGE_SQL) { st ->
            st.bind(charge.processorId.value, charge.chargeId)
            st.executeQuery().use { rs ->
                check(rs.next()) { "Charge row vanished: ${charge.chargeId}" }
                Money(rs.getLong("amount_minor"), Currency.of(rs.getString("currency")))
            }
        }
    }

    private fun insert(record: ReversalRecord): Boolean = prepare(ReversalSql.INSERT_SQL) { st ->
        st.bind(
            record.idempotencyKey.value,
            record.charge.processorId.value,
            record.charge.chargeId,
            record.requested?.amountMinor,
            record.amount.amountMinor,
            record.type.name,
            record.status.name,
            record.attempt,
            record.leaseExpiresAt.toTimestamptz(),
        )
        st.executeUpdate() == 1
    }

    private fun select(sql: String, key: IdempotencyKey): ReversalRecord? = prepare(sql) { st ->
        st.bind(key.value)
        st.executeQuery().use { rs -> if (rs.next()) rs.toRecord() else null }
    }

    private fun <T> prepare(sql: String, block: (PreparedStatement) -> T): T =
        connection.prepareStatement(sql).use(block)
}

private fun PreparedStatement.bind(vararg params: Any?) {
    params.forEachIndexed { i, value -> setObject(i + 1, value) }
}

private fun Instant.toTimestamptz(): OffsetDateTime = OffsetDateTime.ofInstant(this, ZoneOffset.UTC)

private fun ResultSet.toRecord(): ReversalRecord {
    val currency = Currency.of(getString("currency"))
    val requested = getLong("requested_minor").takeUnless { wasNull() }
    return ReversalRecord(
        idempotencyKey = IdempotencyKey(getString("idempotency_key")),
        charge = OriginalCharge(
            processorId = ProcessorId(getString("processor_id")),
            chargeId = getString("charge_id"),
            amount = Money(getLong("charged_minor"), currency),
        ),
        requested = requested?.let { Money(it, currency) },
        amount = Money(getLong("amount_minor"), currency),
        type = ReversalType.valueOf(getString("type")),
        status = ReversalStatus.valueOf(getString("status")),
        attempt = getInt("attempt"),
        leaseExpiresAt = getObject("lease_expires_at", OffsetDateTime::class.java).toInstant(),
        reversalId = getString("reversal_id"),
        rejection = getString("rejection")?.let(RejectionReason::valueOf),
    )
}

private object ReversalSql {
    const val SELECT_SQL = """
        SELECT r.*, c.amount_minor AS charged_minor, c.currency
        FROM payment_reversals r
        JOIN payment_refund_charges c USING (processor_id, charge_id)
        WHERE r.idempotency_key = ?
    """

    const val SELECT_FOR_UPDATE_SQL = "$SELECT_SQL FOR UPDATE OF r"

    const val INSERT_CHARGE_SQL = """
        INSERT INTO payment_refund_charges (processor_id, charge_id, amount_minor, currency)
        VALUES (?, ?, ?, ?)
        ON CONFLICT (processor_id, charge_id) DO NOTHING
    """

    const val LOCK_CHARGE_SQL = """
        SELECT amount_minor, currency FROM payment_refund_charges
        WHERE processor_id = ? AND charge_id = ?
        FOR UPDATE
    """

    const val TOTALS_SQL = """
        SELECT COALESCE(SUM(amount_minor) FILTER (WHERE status = 'SUCCEEDED'), 0) AS reversed,
               COALESCE(SUM(amount_minor) FILTER (WHERE status = 'PENDING'), 0) AS pending
        FROM payment_reversals
        WHERE processor_id = ? AND charge_id = ?
    """

    const val INSERT_SQL = """
        INSERT INTO payment_reversals
            (idempotency_key, processor_id, charge_id, requested_minor, amount_minor, type, status, attempt,
             lease_expires_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT (idempotency_key) DO NOTHING
    """

    const val TAKE_OVER_SQL =
        "UPDATE payment_reversals SET attempt = ?, lease_expires_at = ? WHERE idempotency_key = ?"

    private const val HELD = "idempotency_key = ? AND status = 'PENDING' AND attempt = ?"

    const val SWITCH_SQL = "UPDATE payment_reversals SET type = ? WHERE $HELD"

    const val SUCCEED_SQL = """
        UPDATE payment_reversals SET status = 'SUCCEEDED', reversal_id = ?
        WHERE idempotency_key = ? AND status = 'PENDING' AND type = ?
    """

    const val REJECT_SQL = "UPDATE payment_reversals SET status = 'REJECTED', rejection = ? WHERE $HELD"

    const val RELEASE_SQL =
        "DELETE FROM payment_reversals WHERE idempotency_key = ? AND status = 'PENDING' AND attempt = 1"
}
