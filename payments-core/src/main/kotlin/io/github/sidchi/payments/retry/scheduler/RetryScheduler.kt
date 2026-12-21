package io.github.sidchi.payments.retry.scheduler

import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.retry.RetryEngine
import io.github.sidchi.payments.retry.RetryOutcome
import java.time.Duration

/** What one [RetryScheduler.runDue] pass did. */
public data class RunReport(
    /** Jobs this pass claimed. Always the sum of the counts below. */
    public val claimed: Int,
    /** Runs that ended in an approval. */
    public val succeeded: Int,
    /** Runs that stopped without an approval; the job's history holds the stop reason. */
    public val gaveUp: Int,
    /** Runs parked again for a later attempt. */
    public val rescheduled: Int,
    /** Jobs whose claim was superseded while the worker ran them; the newer claim owns the outcome. */
    public val lost: Int,
    /** Jobs whose run threw. Their lease is left to expire so another pass retries them. */
    public val errored: Int,
) {
    init {
        require(claimed == succeeded + gaveUp + rescheduled + lost + errored) { "Report counts do not add up: $this" }
    }
}

/**
 * Turns [RetryOutcome.Scheduled] outcomes into durable jobs and runs them when they are due.
 *
 * [RetryEngine] returns `Scheduled` when the next attempt is too far off to wait for; this class is the "caller's job
 * scheduler" its documentation refers to. Call [schedule] with that outcome, and call [runDue] on a timer (every few
 * seconds to a minute) from as many processes as you like: [RetryJobStore.claimDue] hands each job to one of them.
 *
 * ```kotlin
 * val outcome = engine.execute(request)
 * if (outcome is RetryOutcome.Scheduled) scheduler.schedule(request, outcome)
 * // elsewhere, on a timer:
 * val report = scheduler.runDue()
 * ```
 *
 * ### Failure behaviour
 *
 * - **Worker crashes mid-run:** nothing is persisted, the lease lapses, another worker claims the job (higher fence)
 *   and resumes from the last persisted history. The attempt that was in flight keeps its idempotency key, and the
 *   engine looks it up before re-sending, so the customer is not charged twice.
 * - **Worker stalls, then wakes after being superseded:** its [RetryJobStore.reschedule]/[RetryJobStore.finish]
 *   throws [StaleClaimException], counted in [RunReport.lost]. The newer claim's result stands.
 * - **The run throws:** counted in [RunReport.errored]; the job is retried after the lease expires. A job that keeps
 *   doing this shows up as a growing [RetryJob.claims].
 *
 * The lease must outlast one [RetryEngine.execute] call, whose in-process waits total at most
 * `maxInlineDelay x attempts`; the default of five minutes is generous for the default policy.
 */
public class RetryScheduler(
    private val store: RetryJobStore,
    private val engine: RetryEngine,
    private val leaseDuration: Duration = DEFAULT_LEASE,
    private val batchSize: Int = DEFAULT_BATCH_SIZE,
    /** Told about every run that threw, so it can be logged or counted; must not throw. */
    private val onError: (RetryJob, Exception) -> Unit = { _, _ -> },
) {
    init {
        requirePositive(leaseDuration)
        require(batchSize >= 1) { "batchSize must be at least 1, was $batchSize" }
    }

    /**
     * Persists [outcome] so a worker resumes the run at [RetryOutcome.Scheduled.nextAttemptAt].
     *
     * @return `false` if a job for this run already exists (a repeated call is harmless).
     */
    public fun schedule(request: ChargeRequest, outcome: RetryOutcome.Scheduled): Boolean =
        store.enqueue(request, outcome.history, outcome.nextAttemptAt)

    /** Claims up to one batch of due jobs, runs each through the engine, and persists the results. */
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    public fun runDue(): RunReport {
        val claims = store.claimDue(batchSize, leaseDuration)
        var succeeded = 0
        var gaveUp = 0
        var rescheduled = 0
        var lost = 0
        var errored = 0
        for (claim in claims) {
            try {
                when (val outcome = engine.execute(claim.job.request, claim.job.history)) {
                    is RetryOutcome.Succeeded -> {
                        store.finish(claim, outcome.history)
                        succeeded++
                    }
                    is RetryOutcome.GaveUp -> {
                        store.finish(claim, outcome.history)
                        gaveUp++
                    }
                    is RetryOutcome.Scheduled -> {
                        store.reschedule(claim, outcome.history, outcome.nextAttemptAt)
                        rescheduled++
                    }
                }
            } catch (stale: StaleClaimException) {
                // Another worker owns the job now; its result stands and ours is dropped.
                lost++
            } catch (failure: Exception) {
                // One bad job must not strand the rest of the batch; its lease expires and it is claimed again.
                onError(claim.job, failure)
                errored++
            }
        }
        return RunReport(claims.size, succeeded, gaveUp, rescheduled, lost, errored)
    }

    /** Defaults. */
    public companion object {
        /** Lease given to each claimed job. */
        public val DEFAULT_LEASE: Duration = Duration.ofMinutes(5)

        /** Jobs claimed per [runDue] pass. */
        public const val DEFAULT_BATCH_SIZE: Int = 25
    }
}
