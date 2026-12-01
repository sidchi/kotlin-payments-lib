package io.github.sidchi.payments.time

import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * Waits for a duration: simulated processor latency, retry backoff. Production code uses [REAL]; tests pass [NONE] or a
 * recorder, so a "3 second timeout" or "back off 2 seconds" test takes microseconds and can assert exactly how long the
 * code would have waited.
 */
public fun interface Sleeper {
    /** Blocks the calling thread for [duration]. */
    public fun sleep(duration: Duration)

    /** Implementations. */
    public companion object {
        /** Really sleeps the calling thread. */
        public val REAL: Sleeper = Sleeper { duration ->
            if (!duration.isNegative && !duration.isZero) TimeUnit.NANOSECONDS.sleep(duration.toNanos())
        }

        /** Returns immediately. */
        public val NONE: Sleeper = Sleeper { }
    }
}
