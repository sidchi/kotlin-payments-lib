package io.github.sidchi.payments.routing

import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.FailureReason
import io.github.sidchi.payments.gateway.ProcessorId
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** State of a [CircuitBreaker]. */
public enum class CircuitState {
    /** Healthy: every call is let through and its outcome recorded in the sliding window. */
    CLOSED,

    /** Tripped: calls are refused without contacting the processor until the open period elapses. */
    OPEN,

    /** Probing: a fixed number of trial calls decide whether to close again or re-open. */
    HALF_OPEN,
}

/**
 * Tuning for a [CircuitBreaker].
 *
 * The breaker trips when, over the last [slidingWindowSize] recorded calls (and at least [minimumCalls] of them), the
 * share of [HealthSignal.FAILURE]s reaches [failureRateThreshold]. It then refuses calls for [openDuration], after
 * which [halfOpenTrialCalls] trial calls are let through: all of them must succeed to close it again.
 */
public data class CircuitBreakerConfig(
    /** Failure share in `(0, 1]` that trips the breaker. */
    public val failureRateThreshold: Double = DEFAULT_FAILURE_RATE_THRESHOLD,
    /** Number of most recent calls the failure rate is computed over. */
    public val slidingWindowSize: Int = DEFAULT_SLIDING_WINDOW_SIZE,
    /** Calls the window must hold before the breaker may trip, so two early timeouts can't open it. */
    public val minimumCalls: Int = DEFAULT_MINIMUM_CALLS,
    /** How long the breaker stays open before probing. */
    public val openDuration: Duration = DEFAULT_OPEN_DURATION,
    /** Trial calls let through while half-open; all must succeed to close the breaker. */
    public val halfOpenTrialCalls: Int = DEFAULT_HALF_OPEN_TRIAL_CALLS,
) {
    init {
        require(failureRateThreshold > 0.0 && failureRateThreshold <= 1.0) {
            "failureRateThreshold must be in (0, 1], was $failureRateThreshold"
        }
        require(slidingWindowSize >= 1) { "slidingWindowSize must be at least 1, was $slidingWindowSize" }
        require(minimumCalls in 1..slidingWindowSize) {
            "minimumCalls must be in 1..$slidingWindowSize, was $minimumCalls"
        }
        require(!openDuration.isNegative && !openDuration.isZero) { "openDuration must be positive, was $openDuration" }
        require(halfOpenTrialCalls >= 1) { "halfOpenTrialCalls must be at least 1, was $halfOpenTrialCalls" }
    }

    /** Defaults sized for a processor handling a few charges per second; tune them to your traffic. */
    public companion object {
        /** Trip when half of the recent calls failed. */
        public const val DEFAULT_FAILURE_RATE_THRESHOLD: Double = 0.5

        /** Judge health over the last 20 calls. */
        public const val DEFAULT_SLIDING_WINDOW_SIZE: Int = 20

        /** Never trip on fewer than 10 calls. */
        public const val DEFAULT_MINIMUM_CALLS: Int = 10

        /** Probe again after 30 seconds. */
        public val DEFAULT_OPEN_DURATION: Duration = Duration.ofSeconds(30)

        /** Three successful probes close the breaker. */
        public const val DEFAULT_HALF_OPEN_TRIAL_CALLS: Int = 3
    }
}

/**
 * What one call says about a processor's health. This is deliberately not the same as "the charge succeeded".
 */
public enum class HealthSignal {
    /** The processor answered: an approval, or a decline relayed from the issuer. */
    SUCCESS,

    /** The processor failed to answer: 503, 429, timeout, dropped connection. */
    FAILURE,

    /** Says nothing about the processor (an invalid request), or the call never completed. */
    IGNORED,
    ;

    /** Classification. */
    public companion object {
        /**
         * Classifies a charge result.
         *
         * - Declines are **successes**: the processor did its job and the issuer said no. Counting them would let a
         *   wave of insufficient-funds declines on renewal day trip the breaker of a perfectly healthy processor.
         * - 429s are **failures**: the connection can't take the current volume, and shedding load to another
         *   processor is exactly what helps.
         * - `INVALID_REQUEST` and `REATTEMPT_BLOCKED` are **ignored**: they reflect the request or the card, not the
         *   processor.
         */
        public fun of(result: ChargeResult): HealthSignal = when (result) {
            is ChargeResult.Approved, is ChargeResult.Declined -> SUCCESS
            is ChargeResult.Failed -> when (result.reason) {
                FailureReason.INVALID_REQUEST, FailureReason.REATTEMPT_BLOCKED -> IGNORED
                FailureReason.TIMEOUT,
                FailureReason.NETWORK_ERROR,
                FailureReason.PROCESSOR_UNAVAILABLE,
                FailureReason.RATE_LIMITED,
                -> FAILURE
            }
        }
    }
}

/**
 * Proof that a [CircuitBreaker] let a call through. Hand it back to [CircuitBreaker.record] with the call's outcome.
 *
 * A permit belongs to the breaker state it was issued in: if the breaker changes state while the call is in flight, the
 * late outcome is discarded rather than counted against the new state (a slow call started while closed must not be
 * mistaken for a half-open probe).
 */
public class CircuitPermit internal constructor(internal val generation: Long)

/** A state change of one processor's breaker. */
public data class CircuitTransition(
    /** Whose breaker changed. */
    public val processorId: ProcessorId,
    /** Previous state. */
    public val from: CircuitState,
    /** New state. */
    public val to: CircuitState,
    /** When it changed. */
    public val at: Instant,
)

/** Observes breaker state changes, e.g. to log or alert. Called outside the breaker's lock; must not block. */
public fun interface CircuitBreakerListener {
    /** Called once per state change. */
    public fun onTransition(transition: CircuitTransition)

    /** Implementations. */
    public companion object {
        /** Ignores every transition. */
        public val NONE: CircuitBreakerListener = CircuitBreakerListener { }
    }
}

/** Point-in-time view of a breaker, for dashboards and tests. */
public data class CircuitBreakerSnapshot(
    /** Whose breaker. */
    public val processorId: ProcessorId,
    /** Current state. */
    public val state: CircuitState,
    /** Calls currently in the sliding window (always 0 unless closed). */
    public val bufferedCalls: Int,
    /** Failures among [bufferedCalls]. */
    public val failedCalls: Int,
    /** When an open breaker will start probing; `null` unless open. */
    public val probeAt: Instant?,
) {
    /** Failure share of the window, or `null` when it is empty. */
    public val failureRate: Double? get() = if (bufferedCalls == 0) null else failedCalls.toDouble() / bufferedCalls
}

/**
 * A count-based circuit breaker for one processor connection.
 *
 * ```
 *            failure rate >= threshold              open period elapsed
 *   CLOSED ─────────────────────────────▶ OPEN ─────────────────────────▶ HALF_OPEN
 *     ▲                                    ▲                                  │
 *     │                                    └──────── any trial fails ─────────┤
 *     └──────────────────────────── all trials succeed ───────────────────────┘
 * ```
 *
 * Usage: [tryAcquire] before calling the processor (a `null` permit means "don't call, fail over"), then [record] the
 * call's [HealthSignal] with that permit, even if the call threw ([HealthSignal.IGNORED]) so a half-open trial slot is
 * not leaked.
 *
 * Time comes from [clock]; the open → half-open move happens lazily on the next [tryAcquire] or [snapshot], so the
 * breaker needs no background thread. Thread-safe; [listener] is notified after the lock is released.
 */
public class CircuitBreaker(
    /** The processor this breaker protects. */
    public val processorId: ProcessorId,
    /** Thresholds and timings. */
    public val config: CircuitBreakerConfig = CircuitBreakerConfig(),
    private val clock: Clock = Clock.systemUTC(),
    private val listener: CircuitBreakerListener = CircuitBreakerListener.NONE,
) {
    private val lock = Any()
    private var current = CircuitState.CLOSED
    private var generation = 0L
    private val window = SlidingWindow(config.slidingWindowSize)
    private var openedAt: Instant? = null
    private var trialPermitsIssued = 0
    private var trialSuccesses = 0

    /** Current state (an open breaker whose period has elapsed reports [CircuitState.HALF_OPEN]). */
    public val state: CircuitState get() = snapshot().state

    /** Returns a permit to call the processor, or `null` when the breaker refuses the call. */
    public fun tryAcquire(): CircuitPermit? = withTransitions { transitions ->
        probeIfDue(transitions)
        when (current) {
            CircuitState.CLOSED -> CircuitPermit(generation)
            CircuitState.OPEN -> null
            CircuitState.HALF_OPEN -> if (trialPermitsIssued < config.halfOpenTrialCalls) {
                trialPermitsIssued++
                CircuitPermit(generation)
            } else {
                null
            }
        }
    }

    /** Records the outcome of a call made under [permit]. Outcomes of permits from an earlier state are discarded. */
    public fun record(permit: CircuitPermit, signal: HealthSignal): Unit = withTransitions { transitions ->
        if (permit.generation == generation) {
            when (current) {
                CircuitState.CLOSED -> recordClosed(signal, transitions)
                CircuitState.HALF_OPEN -> recordHalfOpen(signal, transitions)
                // Unreachable: entering OPEN bumps the generation, so no current permit exists.
                CircuitState.OPEN -> Unit
            }
        }
    }

    /** Closes the breaker and clears its window, e.g. after an operator confirms the processor recovered. */
    public fun reset(): Unit = withTransitions { transitions -> moveTo(CircuitState.CLOSED, transitions) }

    /** Current counters. */
    public fun snapshot(): CircuitBreakerSnapshot = withTransitions { transitions ->
        probeIfDue(transitions)
        CircuitBreakerSnapshot(
            processorId = processorId,
            state = current,
            bufferedCalls = window.size,
            failedCalls = window.failures,
            probeAt = if (current == CircuitState.OPEN) openedAt?.plus(config.openDuration) else null,
        )
    }

    private fun recordClosed(signal: HealthSignal, transitions: MutableList<CircuitTransition>) {
        if (signal == HealthSignal.IGNORED) return
        window.add(failed = signal == HealthSignal.FAILURE)
        val tripped = window.size >= config.minimumCalls &&
            window.failures.toDouble() / window.size >= config.failureRateThreshold
        if (tripped) moveTo(CircuitState.OPEN, transitions)
    }

    private fun recordHalfOpen(signal: HealthSignal, transitions: MutableList<CircuitTransition>) {
        when (signal) {
            HealthSignal.FAILURE -> moveTo(CircuitState.OPEN, transitions)
            HealthSignal.SUCCESS -> {
                trialSuccesses++
                if (trialSuccesses >= config.halfOpenTrialCalls) moveTo(CircuitState.CLOSED, transitions)
            }
            // The trial told us nothing; give its slot to another call.
            HealthSignal.IGNORED -> trialPermitsIssued--
        }
    }

    private fun probeIfDue(transitions: MutableList<CircuitTransition>) {
        val opened = openedAt
        if (current == CircuitState.OPEN && opened != null && !clock.instant().isBefore(opened + config.openDuration)) {
            moveTo(CircuitState.HALF_OPEN, transitions)
        }
    }

    private fun moveTo(next: CircuitState, transitions: MutableList<CircuitTransition>) {
        val now = clock.instant()
        val previous = current
        current = next
        generation++
        window.clear()
        trialPermitsIssued = 0
        trialSuccesses = 0
        openedAt = if (next == CircuitState.OPEN) now else null
        if (previous != next) transitions += CircuitTransition(processorId, previous, next, now)
    }

    private inline fun <T> withTransitions(block: (MutableList<CircuitTransition>) -> T): T {
        val transitions = mutableListOf<CircuitTransition>()
        val result = synchronized(lock) { block(transitions) }
        transitions.forEach(listener::onTransition)
        return result
    }
}

/** Ring buffer of the last `capacity` call outcomes, with a running failure count. Not thread-safe. */
private class SlidingWindow(private val capacity: Int) {
    private val failed = BooleanArray(capacity)
    private var next = 0

    var size: Int = 0
        private set

    var failures: Int = 0
        private set

    fun add(failed: Boolean) {
        if (size == capacity && this.failed[next]) failures--
        this.failed[next] = failed
        if (failed) failures++
        next = (next + 1) % capacity
        if (size < capacity) size++
    }

    fun clear() {
        failed.fill(false)
        next = 0
        size = 0
        failures = 0
    }
}
