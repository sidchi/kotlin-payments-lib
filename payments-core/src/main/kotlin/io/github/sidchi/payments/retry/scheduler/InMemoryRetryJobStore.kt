package io.github.sidchi.payments.retry.scheduler

import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.retry.RetryHistory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * [RetryJobStore] held in memory. For tests, demos and single-process tools; nothing survives a restart.
 *
 * Every method runs under one lock, which trivially satisfies the atomicity the interface demands. Instants are
 * truncated to microseconds so behaviour matches the Postgres store.
 */
public class InMemoryRetryJobStore(
    private val clock: Clock = Clock.systemUTC(),
) : RetryJobStore {
    private data class Row(
        val job: RetryJob,
        /** Expiry of the current claim, or `null` when nobody holds the job. */
        val leaseExpiresAt: Instant?,
    )

    private val lock = Any()
    private val rows = HashMap<IdempotencyKey, Row>()

    override fun enqueue(request: ChargeRequest, history: RetryHistory, runAt: Instant): Boolean {
        requireEnqueueable(request, history)
        val now = now()
        return synchronized(lock) {
            if (request.idempotencyKey in rows) return false
            val job = RetryJob(
                id = request.idempotencyKey,
                request = request,
                history = history,
                state = RetryJobState.SCHEDULED,
                runAt = runAt.truncatedTo(ChronoUnit.MICROS),
                fence = 0,
                claims = 0,
                updatedAt = now,
            )
            rows[job.id] = Row(job, leaseExpiresAt = null)
            true
        }
    }

    override fun claimDue(limit: Int, leaseDuration: Duration): List<RetryClaim> {
        require(limit >= 1) { "limit must be at least 1, was $limit" }
        requirePositive(leaseDuration)
        val now = now()
        val expiresAt = now.plus(leaseDuration).truncatedTo(ChronoUnit.MICROS)
        return synchronized(lock) {
            rows.values
                .filter { row ->
                    row.job.state == RetryJobState.SCHEDULED &&
                        !row.job.runAt.isAfter(now) &&
                        (row.leaseExpiresAt == null || !row.leaseExpiresAt.isAfter(now))
                }
                .sortedWith(compareBy({ it.job.runAt }, { it.job.id.value }))
                .take(limit)
                .map { row ->
                    val job = row.job.copy(fence = row.job.fence + 1, claims = row.job.claims + 1, updatedAt = now)
                    rows[job.id] = Row(job, expiresAt)
                    RetryClaim(job, job.fence, expiresAt)
                }
        }
    }

    override fun extendLease(claim: RetryClaim, leaseDuration: Duration): RetryClaim {
        requirePositive(leaseDuration)
        val now = now()
        val expiresAt = now.plus(leaseDuration).truncatedTo(ChronoUnit.MICROS)
        return synchronized(lock) {
            val row = currentRow(claim)
            rows[claim.job.id] = row.copy(job = row.job.copy(updatedAt = now), leaseExpiresAt = expiresAt)
            claim.copy(leaseExpiresAt = expiresAt)
        }
    }

    override fun reschedule(claim: RetryClaim, history: RetryHistory, runAt: Instant) {
        requireHistoryFor(claim, history)
        val now = now()
        synchronized(lock) {
            val row = currentRow(claim)
            val job = row.job.copy(history = history, runAt = runAt.truncatedTo(ChronoUnit.MICROS), updatedAt = now)
            rows[job.id] = Row(job, leaseExpiresAt = null)
        }
    }

    override fun finish(claim: RetryClaim, history: RetryHistory) {
        requireHistoryFor(claim, history)
        require(history.isFinished) { "Cannot finish job '${claim.job.id}': its history has not stopped" }
        val now = now()
        synchronized(lock) {
            val row = currentRow(claim)
            val job = row.job.copy(history = history, state = RetryJobState.DONE, updatedAt = now)
            rows[job.id] = Row(job, leaseExpiresAt = null)
        }
    }

    override fun find(id: IdempotencyKey): RetryJob? = synchronized(lock) { rows[id]?.job }

    override fun purgeFinishedBefore(cutoff: Instant): Int = synchronized(lock) {
        val doomed = rows.values.filter { it.job.state == RetryJobState.DONE && it.job.updatedAt.isBefore(cutoff) }
        doomed.forEach { rows.remove(it.job.id) }
        doomed.size
    }

    /** The row, provided [claim] is still the job's latest, unsettled claim. Caller holds the lock. */
    private fun currentRow(claim: RetryClaim): Row {
        val row = rows[claim.job.id] ?: throw StaleClaimException(claim)
        val current = row.job.state == RetryJobState.SCHEDULED && row.job.fence == claim.fence
        // Settling clears the lease, so a claim that was already settled finds no lease here.
        if (!current || row.leaseExpiresAt == null) throw StaleClaimException(claim)
        return row
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)
}

/** Validation shared by every [RetryJobStore.enqueue]. */
internal fun requireEnqueueable(request: ChargeRequest, history: RetryHistory) {
    require(history.baseKey == request.idempotencyKey) {
        "History is for '${history.baseKey}' but the request's key is '${request.idempotencyKey}'"
    }
    require(!history.isFinished) { "The run for '${history.baseKey}' already stopped: ${history.stopReason}" }
}

internal fun requireHistoryFor(claim: RetryClaim, history: RetryHistory) {
    require(history.baseKey == claim.job.id) {
        "History is for '${history.baseKey}' but the claim is for '${claim.job.id}'"
    }
}

internal fun requirePositive(duration: Duration) {
    require(!duration.isNegative && !duration.isZero) { "Duration must be positive, was $duration" }
}
