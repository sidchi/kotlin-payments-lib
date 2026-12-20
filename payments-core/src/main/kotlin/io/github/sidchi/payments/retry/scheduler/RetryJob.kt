package io.github.sidchi.payments.retry.scheduler

import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.retry.RetryHistory
import java.time.Instant

/** Where a [RetryJob] is in its life. */
public enum class RetryJobState {
    /** Waiting for [RetryJob.runAt], or being worked on under a lease. */
    SCHEDULED,

    /** The run stopped (approved or given up); the job is kept only for audit until it is purged. */
    DONE,
}

/**
 * A retry run parked until [runAt]: everything [io.github.sidchi.payments.retry.RetryEngine.execute] needs to resume
 * it, i.e. the [request] and the [history] so far.
 *
 * The job is keyed by the run's base idempotency key, so a business event (one renewal of one subscription) has at
 * most one job no matter how many times it is enqueued.
 */
public data class RetryJob(
    /** The run's base idempotency key; also the job's identity. */
    public val id: IdempotencyKey,
    /** The charge to retry. Its key is [id]. */
    public val request: ChargeRequest,
    /** The run so far. */
    public val history: RetryHistory,
    /** Whether the job is waiting or finished. */
    public val state: RetryJobState,
    /** Earliest time a worker may claim the job. */
    public val runAt: Instant,
    /** Highest fencing token handed out for this job; 0 if it was never claimed. See [RetryClaim.fence]. */
    public val fence: Long,
    /** How many times a worker has claimed the job. A count that keeps growing points at a job that crashes workers. */
    public val claims: Int,
    /** When the job last changed. */
    public val updatedAt: Instant,
) {
    init {
        require(request.idempotencyKey == id) { "Job '$id' holds a request for '${request.idempotencyKey}'" }
        require(history.baseKey == id) { "Job '$id' holds a history for '${history.baseKey}'" }
        require(fence >= 0 && claims >= 0) { "fence and claims must not be negative" }
    }
}

/**
 * A worker's exclusive, time-limited right to run one [job].
 *
 * Every claim carries a [fence]: a number that grows each time the job is claimed. The store accepts a result only
 * from the holder of the job's *latest* fence, so a worker that stalled past its [leaseExpiresAt] (a long GC pause, a
 * network partition) cannot overwrite the run's state after another worker has taken the job over. This is the
 * standard fencing-token pattern for leases; the lease alone cannot give that guarantee because a paused worker does
 * not know its lease expired.
 *
 * Fencing protects the *stored history*. It does not stop a stalled worker from sending a charge it was already
 * about to send; that is what the processor-side idempotency keys in [io.github.sidchi.payments.retry.RetryKeys] are
 * for. The two work together: the key makes a duplicate request harmless, the fence makes a duplicate *record*
 * impossible.
 */
public data class RetryClaim(
    /** The job as it was when claimed. */
    public val job: RetryJob,
    /** Fencing token of this claim; equal to [RetryJob.fence] of [job]. */
    public val fence: Long,
    /** When the lease ends and another worker may claim the job. */
    public val leaseExpiresAt: Instant,
) {
    init {
        require(fence == job.fence) { "Claim fence $fence does not match the job's fence ${job.fence}" }
    }
}

/** Thrown when a worker reports a result for a claim that another worker has since superseded, or already settled. */
public class StaleClaimException(
    /** The claim that is no longer current. */
    public val claim: RetryClaim,
) : RuntimeException(
    "Claim ${claim.fence} on retry job '${claim.job.id}' is no longer current; another worker took the job over " +
        "or this claim was already settled",
)
