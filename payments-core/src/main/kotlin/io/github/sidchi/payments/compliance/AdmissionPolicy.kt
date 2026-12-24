package io.github.sidchi.payments.compliance

import io.github.sidchi.payments.domain.DeclineReason
import java.time.Duration
import java.time.Instant

/**
 * The rolling-window arithmetic every [AttemptLedger] shares.
 *
 * A ledger owns *storage and atomicity*; deciding whether one more attempt fits is pure. Keeping the decision here
 * means the in-memory ledger and a database-backed one cannot drift apart on the subtle parts (when a slot frees up,
 * which limit binds), and the shared contract suite only has to test storage behaviour.
 */
public object AdmissionPolicy {
    /** Attempts at or before this instant no longer count towards any of [limits]. */
    public fun horizon(limits: List<AttemptLimit>, now: Instant): Instant =
        now.minus(limits.maxOf<AttemptLimit, Duration> { it.window })

    /**
     * Decides whether one more attempt at [now] fits.
     *
     * @param lockedBy the never-retry decline that locked the credential, if any; it wins over every limit.
     * @param attemptTimes admission times of the attempts the ledger currently holds for the credential.
     */
    public fun decide(
        lockedBy: DeclineReason.Hard?,
        attemptTimes: Collection<Instant>,
        limits: List<AttemptLimit>,
        now: Instant,
    ): Admission {
        if (lockedBy != null) return Admission.Locked(lockedBy)
        val sorted = attemptTimes.sorted()
        // For each full limit, a slot frees up when enough of the oldest attempts in its window have aged out.
        val retryAt = limits.mapNotNull { limit ->
            val inWindow = sorted.filter { it.isAfter(now.minus(limit.window)) }
            val excess = inWindow.size - limit.maxAttempts
            if (excess < 0) null else inWindow[excess].plus(limit.window)
        }.maxOrNull()
        return if (retryAt == null) Admission.Granted else Admission.LimitReached(retryAt)
    }
}
