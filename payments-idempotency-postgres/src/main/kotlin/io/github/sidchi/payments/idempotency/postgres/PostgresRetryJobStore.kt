package io.github.sidchi.payments.idempotency.postgres

import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.retry.RetryHistory
import io.github.sidchi.payments.retry.scheduler.RetryClaim
import io.github.sidchi.payments.retry.scheduler.RetryJob
import io.github.sidchi.payments.retry.scheduler.RetryJobCodec
import io.github.sidchi.payments.retry.scheduler.RetryJobState
import io.github.sidchi.payments.retry.scheduler.RetryJobStore
import io.github.sidchi.payments.retry.scheduler.StaleClaimException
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
import java.sql.Array as SqlArray

private const val STATE_SCHEDULED = "SCHEDULED"
private const val STATE_DONE = "DONE"

/**
 * [RetryJobStore] backed by the `payment_retry_jobs` table (see [PostgresRetrySchema]).
 *
 * Like [PostgresIdempotencyStore], every operation is one auto-committed statement, so it works with any pool and
 * never holds a transaction open while a worker talks to a processor. The two pieces that make it safe to run any
 * number of workers:
 *
 * - **Claiming** is a single `UPDATE ... FROM (SELECT ... FOR UPDATE SKIP LOCKED)`. Rows another worker is claiming at
 *   that instant are skipped, not waited for, so workers never queue behind each other and never receive the same
 *   job. The same statement bumps the row's `fence` and sets its lease.
 * - **Settling** (reschedule, finish, extend) is an `UPDATE ... WHERE fence = ? AND lease_expires_at IS NOT NULL`.
 *   A worker superseded by a later claim matches no row and gets [StaleClaimException]; so does a worker settling
 *   the same claim twice, because settling clears the lease.
 *
 * Time comes from [clock], not the database's `now()`, so lease arithmetic is consistent with the caller and testable;
 * keep lease durations far larger than any clock skew between hosts. Instants are truncated to microseconds.
 */
public class PostgresRetryJobStore(
    private val dataSource: DataSource,
    private val clock: Clock = Clock.systemUTC(),
) : RetryJobStore {
    override fun enqueue(request: ChargeRequest, history: RetryHistory, runAt: Instant): Boolean {
        require(history.baseKey == request.idempotencyKey) {
            "History is for '${history.baseKey}' but the request's key is '${request.idempotencyKey}'"
        }
        require(!history.isFinished) { "The run for '${history.baseKey}' already stopped: ${history.stopReason}" }
        val now = now().toTimestamptz()
        return dataSource.connection.use { connection ->
            connection.prepareStatement(ENQUEUE_SQL).use { st ->
                val (requestKeys, requestValues) = connection.flatten(RetryJobCodec.encodeRequest(request))
                val (historyKeys, historyValues) = connection.flatten(RetryJobCodec.encodeHistory(history))
                st.bind(
                    request.idempotencyKey.value,
                    requestKeys,
                    requestValues,
                    historyKeys,
                    historyValues,
                    runAt.truncatedTo(ChronoUnit.MICROS).toTimestamptz(),
                    now,
                    now,
                )
                st.executeUpdate() > 0
            }
        }
    }

    override fun claimDue(limit: Int, leaseDuration: Duration): List<RetryClaim> {
        require(limit >= 1) { "limit must be at least 1, was $limit" }
        require(!leaseDuration.isNegative && !leaseDuration.isZero) { "Lease duration must be positive" }
        val now = now()
        val expiresAt = now.plus(leaseDuration).truncatedTo(ChronoUnit.MICROS)
        return dataSource.connection.use { connection ->
            connection.prepareStatement(CLAIM_SQL).use { st ->
                // Parameters: now (due), now (lease lapsed), limit, lease expiry, updated_at.
                val at = now.toTimestamptz()
                st.bind(at, at, limit, expiresAt.toTimestamptz(), at)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            val job = rs.toJob()
                            add(RetryClaim(job, job.fence, expiresAt))
                        }
                    }
                }
            }
        }.sortedWith(compareBy({ it.job.runAt }, { it.job.id.value }))
    }

    override fun extendLease(claim: RetryClaim, leaseDuration: Duration): RetryClaim {
        require(!leaseDuration.isNegative && !leaseDuration.isZero) { "Lease duration must be positive" }
        val now = now()
        val expiresAt = now.plus(leaseDuration).truncatedTo(ChronoUnit.MICROS)
        val updated = dataSource.connection.use { connection ->
            connection.prepareStatement(EXTEND_SQL).use { st ->
                st.bind(expiresAt.toTimestamptz(), now.toTimestamptz(), claim.job.id.value, claim.fence)
                st.executeUpdate()
            }
        }
        if (updated == 0) throw StaleClaimException(claim)
        return claim.copy(leaseExpiresAt = expiresAt)
    }

    override fun reschedule(claim: RetryClaim, history: RetryHistory, runAt: Instant) {
        settle(claim, history, STATE_SCHEDULED, runAt.truncatedTo(ChronoUnit.MICROS))
    }

    override fun finish(claim: RetryClaim, history: RetryHistory) {
        require(history.isFinished) { "Cannot finish job '${claim.job.id}': its history has not stopped" }
        settle(claim, history, STATE_DONE, runAt = null)
    }

    override fun find(id: IdempotencyKey): RetryJob? = dataSource.connection.use { it.select(id) }

    override fun purgeFinishedBefore(cutoff: Instant): Int = dataSource.connection.use { connection ->
        connection.prepareStatement(PURGE_SQL).use { st ->
            st.bind(cutoff.toTimestamptz())
            st.executeUpdate()
        }
    }

    private fun settle(claim: RetryClaim, history: RetryHistory, state: String, runAt: Instant?) {
        require(history.baseKey == claim.job.id) {
            "History is for '${history.baseKey}' but the claim is for '${claim.job.id}'"
        }
        val now = now().toTimestamptz()
        val updated = dataSource.connection.use { connection ->
            connection.prepareStatement(SETTLE_SQL).use { st ->
                val (historyKeys, historyValues) = connection.flatten(RetryJobCodec.encodeHistory(history))
                // A null run time (finishing) keeps the column as it was: COALESCE(NULL, run_at).
                st.bind(
                    historyKeys,
                    historyValues,
                    state,
                    runAt?.toTimestamptz(),
                    now,
                    claim.job.id.value,
                    claim.fence,
                )
                st.executeUpdate()
            }
        }
        if (updated == 0) throw StaleClaimException(claim)
    }

    private fun Connection.select(id: IdempotencyKey): RetryJob? = prepareStatement(SELECT_SQL).use { st ->
        st.bind(id.value)
        st.executeQuery().use { rs -> if (rs.next()) rs.toJob() else null }
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private companion object {
        val ENQUEUE_SQL = """
            INSERT INTO payment_retry_jobs
                (id, request, history, state, run_at, fence, claims, created_at, updated_at)
            VALUES (?, jsonb_object(?::text[], ?::text[]), jsonb_object(?::text[], ?::text[]),
                    '$STATE_SCHEDULED', ?, 0, 0, ?, ?)
            ON CONFLICT (id) DO NOTHING
        """.trimIndent()

        val CLAIM_SQL = """
            WITH due AS (
                SELECT id
                  FROM payment_retry_jobs
                 WHERE state = '$STATE_SCHEDULED'
                   AND run_at <= ?
                   AND (lease_expires_at IS NULL OR lease_expires_at <= ?)
                 ORDER BY run_at, id
                 LIMIT ?
                   FOR UPDATE SKIP LOCKED
            )
            UPDATE payment_retry_jobs j
               SET fence = j.fence + 1,
                   claims = j.claims + 1,
                   lease_expires_at = ?,
                   updated_at = ?
              FROM due
             WHERE j.id = due.id
            RETURNING $JOB_COLUMNS
        """.trimIndent()

        val EXTEND_SQL = """
            UPDATE payment_retry_jobs
               SET lease_expires_at = ?, updated_at = ?
             WHERE id = ? AND fence = ? AND state = '$STATE_SCHEDULED' AND lease_expires_at IS NOT NULL
        """.trimIndent()

        val SETTLE_SQL = """
            UPDATE payment_retry_jobs
               SET history = jsonb_object(?::text[], ?::text[]),
                   state = ?,
                   run_at = COALESCE(?, run_at),
                   lease_expires_at = NULL,
                   updated_at = ?
             WHERE id = ? AND fence = ? AND state = '$STATE_SCHEDULED' AND lease_expires_at IS NOT NULL
        """.trimIndent()

        val SELECT_SQL = """
            SELECT $JOB_COLUMNS FROM payment_retry_jobs j WHERE j.id = ?
        """.trimIndent()

        val PURGE_SQL = """
            DELETE FROM payment_retry_jobs WHERE state = '$STATE_DONE' AND updated_at < ?
        """.trimIndent()
    }
}

/** Columns every statement returns, as [toJob] reads them; jsonb objects come back as key and value arrays. */
private const val JOB_COLUMNS = """
    j.id, j.state, j.run_at, j.fence, j.claims, j.updated_at,
    (SELECT array_agg(e.key ORDER BY e.key) FROM jsonb_each_text(j.request) e) AS request_keys,
    (SELECT array_agg(e.value ORDER BY e.key) FROM jsonb_each_text(j.request) e) AS request_values,
    (SELECT array_agg(e.key ORDER BY e.key) FROM jsonb_each_text(j.history) e) AS history_keys,
    (SELECT array_agg(e.value ORDER BY e.key) FROM jsonb_each_text(j.history) e) AS history_values
"""

private fun ResultSet.toJob(): RetryJob {
    val id = IdempotencyKey(getString("id"))
    val request = RetryJobCodec.decodeRequest(jsonbColumn("request"))
    val history = RetryJobCodec.decodeHistory(jsonbColumn("history"))
    return RetryJob(
        id = id,
        request = request,
        history = history,
        state = when (val state = getString("state")) {
            STATE_SCHEDULED -> RetryJobState.SCHEDULED
            STATE_DONE -> RetryJobState.DONE
            else -> error("Unknown retry job state '$state' for '$id'")
        },
        runAt = getInstant("run_at"),
        fence = getLong("fence"),
        claims = getInt("claims"),
        updatedAt = getInstant("updated_at"),
    )
}

private fun ResultSet.jsonbColumn(name: String): Map<String, String> {
    val keys = getStringArray("${name}_keys")
    val values = getStringArray("${name}_values")
    check(keys.size == values.size) { "Corrupt $name for job '${getString("id")}'" }
    return keys.zip(values).toMap()
}

private fun ResultSet.getInstant(column: String): Instant =
    getObject(column, OffsetDateTime::class.java).toInstant()

private fun ResultSet.getStringArray(column: String): List<String> =
    (getArray(column).array as Array<*>).map { it.toString() }

/** Splits [fields] into the sorted key and value arrays `jsonb_object(text[], text[])` takes. */
private fun Connection.flatten(fields: Map<String, String>): Pair<SqlArray, SqlArray> {
    val sorted = fields.toSortedMap()
    return createArrayOf("text", sorted.keys.toTypedArray()) to createArrayOf("text", sorted.values.toTypedArray())
}

/** Binds [params] to the statement's placeholders in order; pgjdbc maps each type (text, text[], timestamptz). */
private fun PreparedStatement.bind(vararg params: Any?) {
    params.forEachIndexed { i, value -> setObject(i + 1, value) }
}

private fun Instant.toTimestamptz(): OffsetDateTime = OffsetDateTime.ofInstant(this, ZoneOffset.UTC)
