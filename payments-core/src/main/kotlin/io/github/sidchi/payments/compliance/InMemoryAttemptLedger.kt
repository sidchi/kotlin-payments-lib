package io.github.sidchi.payments.compliance

import io.github.sidchi.payments.domain.DeclineReason
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * [AttemptLedger] for tests and single-instance services. State is lost on restart and isn't shared between
 * processes.
 *
 * Each credential's state is immutable and replaced inside [ConcurrentHashMap.compute], which makes admission atomic
 * per credential without a global lock. Attempts older than the longest applicable window are pruned as their
 * credential is touched.
 */
public class InMemoryAttemptLedger : AttemptLedger {
    private data class Entry(val at: Instant, val inFlight: Int, val counted: Boolean)

    private data class State(
        val attempts: Map<AttemptId, Entry> = emptyMap(),
        val lockedBy: DeclineReason.Hard? = null,
    )

    private val states = ConcurrentHashMap<CredentialId, State>()

    override fun admit(
        credential: CredentialId,
        attempt: AttemptId,
        limits: List<AttemptLimit>,
        now: Instant,
    ): Admission {
        require(limits.isNotEmpty()) { "At least one limit is required" }
        var admission: Admission = Admission.Granted
        states.compute(credential) { _, existing ->
            val state = existing ?: State()
            val held = state.attempts[attempt]
            if (held != null) {
                admission = Admission.Granted
                state.copy(attempts = state.attempts + (attempt to held.copy(inFlight = held.inFlight + 1)))
            } else {
                val live = prune(state.attempts, limits, now)
                admission = decide(state.lockedBy, live.values.map { it.at }, limits, now)
                val next = if (admission == Admission.Granted) {
                    live + (attempt to Entry(now, inFlight = 1, counted = false))
                } else {
                    live
                }
                state.copy(attempts = next).takeUnless { it == State() }
            }
        }
        return admission
    }

    override fun settle(credential: CredentialId, attempt: AttemptId, settlement: Settlement) {
        states.compute(credential) { _, existing ->
            val state = existing ?: State()
            val attempts = settled(state.attempts, attempt, settlement)
            val lockedBy = (settlement as? Settlement.NeverRetry)?.reason ?: state.lockedBy
            State(attempts, lockedBy).takeUnless { it == State() }
        }
    }

    private fun settled(
        attempts: Map<AttemptId, Entry>,
        attempt: AttemptId,
        settlement: Settlement,
    ): Map<AttemptId, Entry> {
        val held = attempts[attempt] ?: return attempts
        val remaining = (held.inFlight - 1).coerceAtLeast(0)
        return when (settlement) {
            Settlement.Approved -> attempts - attempt
            Settlement.NotSent ->
                if (remaining == 0 && !held.counted) {
                    attempts - attempt
                } else {
                    attempts + (attempt to held.copy(inFlight = remaining))
                }
            Settlement.Counted, is Settlement.NeverRetry ->
                attempts + (attempt to held.copy(inFlight = remaining, counted = true))
        }
    }

    private fun prune(
        attempts: Map<AttemptId, Entry>,
        limits: List<AttemptLimit>,
        now: Instant,
    ): Map<AttemptId, Entry> {
        val horizon = now.minus(limits.maxOf<AttemptLimit, Duration> { it.window })
        return attempts.filterValues { it.at.isAfter(horizon) }
    }

    private fun decide(
        lockedBy: DeclineReason.Hard?,
        times: List<Instant>,
        limits: List<AttemptLimit>,
        now: Instant,
    ): Admission {
        if (lockedBy != null) return Admission.Locked(lockedBy)
        val sorted = times.sorted()
        // For each full limit, a slot frees up when enough of the oldest attempts in its window have aged out.
        val retryAt = limits.mapNotNull { limit ->
            val inWindow = sorted.filter { it.isAfter(now.minus(limit.window)) }
            val excess = inWindow.size - limit.maxAttempts
            if (excess < 0) null else inWindow[excess].plus(limit.window)
        }.maxOrNull()
        return if (retryAt == null) Admission.Granted else Admission.LimitReached(retryAt)
    }
}
