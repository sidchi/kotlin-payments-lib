package io.github.sidchi.payments.idempotency.postgres

import io.github.sidchi.payments.compliance.Admission
import io.github.sidchi.payments.compliance.AdmissionPolicy
import io.github.sidchi.payments.compliance.AttemptId
import io.github.sidchi.payments.compliance.AttemptLedger
import io.github.sidchi.payments.compliance.AttemptLimit
import io.github.sidchi.payments.compliance.CredentialId
import io.github.sidchi.payments.compliance.HardDeclineCodes
import io.github.sidchi.payments.compliance.Settlement
import io.github.sidchi.payments.domain.DeclineReason
import java.sql.Connection
import java.sql.PreparedStatement
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import javax.sql.DataSource

/**
 * [AttemptLedger] backed by the `payment_attempts` and `payment_credential_locks` tables (see
 * [PostgresRoutingSchema]), shared by every instance of a service.
 *
 * ### How admission stays atomic across instances
 *
 * [admit] must check the limits and reserve the slot as one step, or concurrent renewals on one card, handled by
 * different pods, would all see the last free slot. Each [admit] and [settle] therefore runs in one transaction that
 * first takes a **transaction-scoped advisory lock keyed by the credential** (`pg_advisory_xact_lock`). Operations on
 * one credential queue up behind each other; operations on different credentials never wait for each other. Under that
 * lock the transaction reads the credential's live attempts, asks [AdmissionPolicy] whether one more fits (the same
 * arithmetic [io.github.sidchi.payments.compliance.InMemoryAttemptLedger] uses), and inserts the row, and the lock is
 * released by the commit.
 *
 * An advisory lock rather than `SERIALIZABLE` or `SELECT ... FOR UPDATE` because the thing being protected is an
 * aggregate over rows that may not exist yet: row locks cannot lock an absent row, and serializable isolation turns
 * contention into retried transactions. Two credentials whose lock keys hash to the same value merely share a lock.
 * The transaction runs at `READ COMMITTED`, so each statement sees what the previous lock holder committed.
 *
 * A caller that crashes between [admit] and [settle] leaves the attempt counted (in flight, not yet counted as
 * settled, but still inside every window): the safe direction, as the [AttemptLedger] contract requires.
 *
 * Time comes from the `now` the caller passes to [admit]; [clock] only stamps credential locks. Instants are truncated
 * to microseconds. Keep rows from piling up with [purgeAttemptsBefore]; credential locks are never purged.
 */
public class PostgresAttemptLedger(
    private val dataSource: DataSource,
    private val clock: Clock = Clock.systemUTC(),
) : AttemptLedger {
    override fun admit(
        credential: CredentialId,
        attempt: AttemptId,
        limits: List<AttemptLimit>,
        now: Instant,
    ): Admission {
        require(limits.isNotEmpty()) { "At least one limit is required" }
        val at = now.truncatedTo(ChronoUnit.MICROS)
        return inTransaction { rows ->
            rows.lockCredential(credential)
            if (rows.markResend(credential, attempt)) {
                Admission.Granted
            } else {
                rows.prune(credential, AdmissionPolicy.horizon(limits, at))
                val admission = AdmissionPolicy.decide(
                    lockedBy = rows.lockReason(credential),
                    attemptTimes = rows.attemptTimes(credential),
                    limits = limits,
                    now = at,
                )
                if (admission == Admission.Granted) rows.insert(credential, attempt, at)
                admission
            }
        }
    }

    override fun settle(credential: CredentialId, attempt: AttemptId, settlement: Settlement) {
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        inTransaction { rows ->
            rows.lockCredential(credential)
            when (settlement) {
                Settlement.Approved -> rows.update(AttemptLedgerSql.DELETE_SQL, credential, attempt)
                Settlement.NotSent -> {
                    rows.update(AttemptLedgerSql.RELEASE_SQL, credential, attempt)
                    rows.update(AttemptLedgerSql.DELETE_IDLE_SQL, credential, attempt)
                }
                Settlement.Counted -> rows.update(AttemptLedgerSql.COUNT_SQL, credential, attempt)
                is Settlement.NeverRetry -> {
                    rows.writeLock(credential, settlement.reason, now)
                    rows.update(AttemptLedgerSql.COUNT_SQL, credential, attempt)
                }
            }
        }
    }

    /**
     * Deletes attempts admitted before [cutoff] and returns how many there were. Pass a cutoff older than your longest
     * [AttemptLimit.window]; an attempt past every window no longer affects any decision. Credential locks are kept.
     */
    public fun purgeAttemptsBefore(cutoff: Instant): Int = dataSource.connection.use { connection ->
        connection.prepareStatement(AttemptLedgerSql.PURGE_SQL).use { st ->
            st.bind(cutoff.toTimestamptz())
            st.executeUpdate()
        }
    }

    private fun <T> inTransaction(block: (AttemptRows) -> T): T = dataSource.connection.use { connection ->
        connection.autoCommit = false
        connection.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
        var committed = false
        try {
            val result = block(AttemptRows(connection))
            connection.commit()
            committed = true
            result
        } finally {
            if (!committed) runCatching { connection.rollback() }
            connection.autoCommit = true
        }
    }
}

private fun PreparedStatement.bind(vararg params: Any?) {
    params.forEachIndexed { i, value -> setObject(i + 1, value) }
}

private fun Instant.toTimestamptz(): OffsetDateTime = OffsetDateTime.ofInstant(this, ZoneOffset.UTC)

/** The statements the ledger runs inside one transaction; every call assumes the credential's lock is held. */
private class AttemptRows(private val connection: Connection) {
    fun lockCredential(credential: CredentialId) {
        connection.prepareStatement(AttemptLedgerSql.ADVISORY_LOCK_SQL).use { st ->
            st.bind(AttemptLedgerSql.LOCK_NAMESPACE + credential.value)
            st.executeQuery().use { it.next() }
        }
    }

    /** Counts one more send of an attempt the ledger already holds; `false` if the attempt is new. */
    fun markResend(credential: CredentialId, attempt: AttemptId): Boolean =
        update(AttemptLedgerSql.RESEND_SQL, credential, attempt) > 0

    fun prune(credential: CredentialId, horizon: Instant) {
        connection.prepareStatement(AttemptLedgerSql.PRUNE_SQL).use { st ->
            st.bind(credential.value, horizon.toTimestamptz())
            st.executeUpdate()
        }
    }

    fun lockReason(credential: CredentialId): DeclineReason.Hard? =
        connection.prepareStatement(AttemptLedgerSql.SELECT_LOCK_SQL).use { st ->
            st.bind(credential.value)
            st.executeQuery().use { rs -> if (rs.next()) HardDeclineCodes.decode(rs.getString("reason")) else null }
        }

    fun attemptTimes(credential: CredentialId): List<Instant> =
        connection.prepareStatement(AttemptLedgerSql.SELECT_TIMES_SQL).use { st ->
            st.bind(credential.value)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.getObject("attempted_at", OffsetDateTime::class.java).toInstant())
                }
            }
        }

    fun insert(credential: CredentialId, attempt: AttemptId, at: Instant) {
        connection.prepareStatement(AttemptLedgerSql.INSERT_SQL).use { st ->
            st.bind(
                credential.value,
                attempt.processorId.value,
                attempt.idempotencyKey.value,
                at.toTimestamptz(),
            )
            st.executeUpdate()
        }
    }

    fun writeLock(credential: CredentialId, reason: DeclineReason.Hard, at: Instant) {
        connection.prepareStatement(AttemptLedgerSql.UPSERT_LOCK_SQL).use { st ->
            st.bind(credential.value, HardDeclineCodes.encode(reason), at.toTimestamptz())
            st.executeUpdate()
        }
    }

    /** Runs a statement whose parameters are the three parts of an attempt's primary key. */
    fun update(sql: String, credential: CredentialId, attempt: AttemptId): Int =
        connection.prepareStatement(sql).use { st ->
            st.bind(credential.value, attempt.processorId.value, attempt.idempotencyKey.value)
            st.executeUpdate()
        }
}

private object AttemptLedgerSql {
    /** Keeps this module's advisory-lock keys apart from any the application takes on the same database. */
    const val LOCK_NAMESPACE = "payments.attempt-ledger:"

    const val ADVISORY_LOCK_SQL = "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))"

    const val KEY = "credential_id = ? AND processor_id = ? AND idempotency_key = ?"

    const val RESEND_SQL = "UPDATE payment_attempts SET in_flight = in_flight + 1 WHERE $KEY"

    const val PRUNE_SQL = "DELETE FROM payment_attempts WHERE credential_id = ? AND attempted_at <= ?"

    const val SELECT_LOCK_SQL = "SELECT reason FROM payment_credential_locks WHERE credential_id = ?"

    const val SELECT_TIMES_SQL = "SELECT attempted_at FROM payment_attempts WHERE credential_id = ?"

    const val INSERT_SQL = """
        INSERT INTO payment_attempts
            (credential_id, processor_id, idempotency_key, attempted_at, in_flight, counted)
        VALUES (?, ?, ?, ?, 1, false)
    """

    const val DELETE_SQL = "DELETE FROM payment_attempts WHERE $KEY"

    // A send that never reached the issuer gives its in-flight claim back...
    const val RELEASE_SQL = "UPDATE payment_attempts SET in_flight = GREATEST(in_flight - 1, 0) WHERE $KEY"

    // ...and the row goes away only if nothing else holds it: no other send in flight, no earlier counted send.
    const val DELETE_IDLE_SQL = "DELETE FROM payment_attempts WHERE $KEY AND in_flight = 0 AND NOT counted"

    const val COUNT_SQL =
        "UPDATE payment_attempts SET in_flight = GREATEST(in_flight - 1, 0), counted = true WHERE $KEY"

    const val UPSERT_LOCK_SQL = """
        INSERT INTO payment_credential_locks (credential_id, reason, locked_at)
        VALUES (?, ?, ?)
        ON CONFLICT (credential_id)
        DO UPDATE SET reason = EXCLUDED.reason, locked_at = EXCLUDED.locked_at
    """

    const val PURGE_SQL = "DELETE FROM payment_attempts WHERE attempted_at < ?"
}
