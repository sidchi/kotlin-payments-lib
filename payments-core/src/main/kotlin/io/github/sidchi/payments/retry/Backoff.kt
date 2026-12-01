package io.github.sidchi.payments.retry

import java.time.Duration
import kotlin.math.pow
import kotlin.random.Random

/**
 * How long to wait before each retry of one kind of failure, and when to stop retrying it.
 *
 * A backoff is a pure function of the retry number plus a [Random] for jitter, so the same seed always produces the
 * same schedule. Implementations must be thread-safe; the [Random] passed in is used under the caller's lock.
 */
public fun interface Backoff {
    /**
     * Delay before retry number [retry] (`1` for the first retry), or `null` when no further retry is allowed.
     */
    public fun delayBefore(retry: Int, random: Random): Duration?

    /** Ready-made backoffs. */
    public companion object {
        /** Never retries. */
        public val NEVER: Backoff = Backoff { _, _ -> null }
    }
}

/**
 * Randomizes a backoff delay so that many clients failing at the same moment (a processor brown-out, a batch renewal
 * run at midnight) do not retry in lockstep and knock the recovering processor over again.
 *
 * Given the un-jittered delay `d`:
 */
public enum class Jitter {
    /** Exactly `d`. Predictable, but every client retries at the same instant. */
    NONE {
        override fun apply(ceiling: Duration, random: Random): Duration = ceiling
    },

    /**
     * Uniform in `[0, d]`. Spreads retries the most and minimizes total work under contention; the right default for
     * calls to a shared processor.
     */
    FULL {
        override fun apply(ceiling: Duration, random: Random): Duration =
            Duration.ofNanos(random.nextLong(ceiling.toNanos() + 1))
    },

    /** Uniform in `[d/2, d]`. Keeps a guaranteed minimum wait while still spreading clients out. */
    EQUAL {
        override fun apply(ceiling: Duration, random: Random): Duration {
            val nanos = ceiling.toNanos()
            val half = nanos / 2
            return Duration.ofNanos(half + random.nextLong(nanos - half + 1))
        }
    },
    ;

    /** Returns the jittered delay for an un-jittered [ceiling]. */
    public abstract fun apply(ceiling: Duration, random: Random): Duration
}

/**
 * Capped exponential backoff: the n-th retry waits up to `min(max, initial × multiplier^(n-1))`, randomized by
 * [jitter], for at most [maxRetries] retries.
 *
 * Suited to failures that clear in seconds: processor 503s, 429s, timeouts, issuer stand-in outages.
 */
public data class ExponentialBackoff(
    /** Un-jittered delay before the first retry. */
    public val initial: Duration,
    /** Upper bound on the un-jittered delay. */
    public val max: Duration,
    /** Retries allowed before giving up. */
    public val maxRetries: Int,
    /** Growth factor per retry; at least 1. */
    public val multiplier: Double = DEFAULT_MULTIPLIER,
    /** Randomization applied to each delay. */
    public val jitter: Jitter = Jitter.FULL,
) : Backoff {
    init {
        require(!initial.isNegative && !initial.isZero) { "Initial delay must be positive, was $initial" }
        require(max >= initial) { "Max delay $max must be at least the initial delay $initial" }
        require(maxRetries >= 0) { "maxRetries must not be negative, was $maxRetries" }
        require(multiplier.isFinite() && multiplier >= 1.0) { "Multiplier must be finite and >= 1, was $multiplier" }
    }

    /** The un-jittered delay before retry number [retry]; ignores [maxRetries]. */
    public fun ceiling(retry: Int): Duration {
        require(retry >= 1) { "Retry numbers start at 1, was $retry" }
        // Computed in floating point so a large retry number saturates at `max` instead of overflowing.
        val nanos = initial.toNanos() * multiplier.pow(retry - 1)
        return if (nanos >= max.toNanos()) max else Duration.ofNanos(nanos.toLong())
    }

    override fun delayBefore(retry: Int, random: Random): Duration? {
        val ceiling = ceiling(retry)
        return if (retry > maxRetries) null else jitter.apply(ceiling, random)
    }

    private companion object {
        const val DEFAULT_MULTIPLIER = 2.0
    }
}

/**
 * An explicit schedule: retry `n` waits `delays[n-1]` plus a uniform random amount in `[0, spread]`, and there are
 * no retries beyond the list.
 *
 * Suited to soft declines that clear in days, not seconds: a renewal declined for insufficient funds is worth retrying
 * after the customer's likely payday, not 200 ms later. [spread] keeps a large renewal batch from hitting every issuer
 * at the same minute.
 */
public data class FixedSchedule(
    /** Delay before each retry, in order. Empty means never retry. */
    public val delays: List<Duration>,
    /** Upper bound of the random amount added to each delay. */
    public val spread: Duration = Duration.ZERO,
) : Backoff {
    init {
        require(delays.none { it.isNegative }) { "Delays must not be negative, were $delays" }
        require(!spread.isNegative) { "Spread must not be negative, was $spread" }
    }

    override fun delayBefore(retry: Int, random: Random): Duration? {
        require(retry >= 1) { "Retry numbers start at 1, was $retry" }
        val base = delays.getOrNull(retry - 1)
        return when {
            base == null -> null
            spread.isZero -> base
            else -> base.plusNanos(random.nextLong(spread.toNanos() + 1))
        }
    }

    /** Factories. */
    public companion object {
        /** A schedule of [delays] with an optional random [spread]. */
        public fun of(vararg delays: Duration, spread: Duration = Duration.ZERO): FixedSchedule =
            FixedSchedule(delays.toList(), spread)
    }
}
