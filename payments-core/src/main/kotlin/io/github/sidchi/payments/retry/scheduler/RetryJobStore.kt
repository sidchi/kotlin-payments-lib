package io.github.sidchi.payments.retry.scheduler

import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.retry.RetryHistory
import java.time.Duration
import java.time.Instant

/**
 * Durable storage for retry runs that were [scheduled][io.github.sidchi.payments.retry.RetryOutcome.Scheduled] for
 * later, with exactly-one-worker-at-a-time claiming.
 *
 * Protocol for a worker:
 *
 * 1. [claimDue] — take jobs whose time has come. Each returned [RetryClaim] is a lease with a fencing token.
 * 2. Run the retry engine with the job's request and history.
 * 3. Report the result with [reschedule] (the run needs another, later attempt) or [finish] (the run stopped).
 *    A long run may call [extendLease] first.
 *
 * If the worker crashes between 1 and 3 it reports nothing; when the lease expires the job becomes claimable again with
 * a higher fence, and the next worker resumes from the last *persisted* history. Because a crash can lose an attempt's
 * outcome but never its idempotency key, the engine's lookup-before-resend rule resolves it safely.
 *
 * Implementations must make every method atomic, and must let two concurrent [claimDue] calls return disjoint jobs.
 * Behaviour is pinned down by the shared contract suite in the `payments-core` test fixtures
 * (`retryJobStoreContract`); run it against every implementation.
 */
public interface RetryJobStore {
    /**
     * Stores a new job for [request] that becomes claimable at [runAt].
     *
     * Idempotent per [RetryHistory.baseKey]: if a job for the key exists, in any state, nothing changes and `false` is
     * returned. That makes it safe to call from a billing job that may itself be retried.
     *
     * @throws IllegalArgumentException if [history] is for a different key than [request], or already finished.
     */
    public fun enqueue(request: ChargeRequest, history: RetryHistory, runAt: Instant): Boolean

    /**
     * Claims up to [limit] jobs that are [SCHEDULED][RetryJobState.SCHEDULED], due, and not currently leased, oldest
     * [RetryJob.runAt] first. Each gets a lease of [leaseDuration] and a new fence; [leaseDuration] must comfortably
     * exceed the longest a single run takes, or a live worker will be taken over.
     *
     * Concurrent callers never receive the same job.
     */
    public fun claimDue(limit: Int, leaseDuration: Duration): List<RetryClaim>

    /**
     * Pushes the lease of a claim out to [leaseDuration] from now, returning the updated claim.
     *
     * @throws StaleClaimException if the claim is no longer current.
     */
    public fun extendLease(claim: RetryClaim, leaseDuration: Duration): RetryClaim

    /**
     * Records the run's progress and parks the job until [runAt], ending the claim.
     *
     * Succeeds even if the lease has lapsed, provided nobody has claimed the job since: the work did happen.
     *
     * @throws StaleClaimException if another worker has claimed the job since, or this claim was already settled.
     */
    public fun reschedule(claim: RetryClaim, history: RetryHistory, runAt: Instant)

    /**
     * Records the run's final [history] and marks the job [DONE][RetryJobState.DONE], ending the claim.
     *
     * @throws StaleClaimException as for [reschedule].
     * @throws IllegalArgumentException if [history] has not stopped.
     */
    public fun finish(claim: RetryClaim, history: RetryHistory)

    /** The job for [id], or `null`. For diagnostics, dashboards and tests. */
    public fun find(id: IdempotencyKey): RetryJob?

    /** Deletes [DONE][RetryJobState.DONE] jobs last updated before [cutoff] and returns how many were removed. */
    public fun purgeFinishedBefore(cutoff: Instant): Int
}
