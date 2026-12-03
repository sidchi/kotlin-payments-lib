package io.github.sidchi.payments.routing

import io.github.sidchi.payments.gateway.ProcessorId
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap

/**
 * One [CircuitBreaker] per processor connection, created on first use.
 *
 * Breakers are keyed by [ProcessorId], which names a *connection* (processor plus account or region): a Meridian US
 * outage must not trip the breaker for Meridian EU. Share one registry across every router and worker in a process so
 * they all see the same health.
 *
 * Thread-safe.
 */
public class CircuitBreakerRegistry(
    /** Config for processors without an override. */
    public val defaultConfig: CircuitBreakerConfig = CircuitBreakerConfig(),
    /** Per-processor configs, e.g. a smaller window for a low-volume connection. */
    public val overrides: Map<ProcessorId, CircuitBreakerConfig> = emptyMap(),
    private val clock: Clock = Clock.systemUTC(),
    private val listener: CircuitBreakerListener = CircuitBreakerListener.NONE,
) {
    private val breakers = ConcurrentHashMap<ProcessorId, CircuitBreaker>()

    /** The breaker for [processorId], created with its config on first call. */
    public fun breakerFor(processorId: ProcessorId): CircuitBreaker = breakers.computeIfAbsent(processorId) {
        CircuitBreaker(it, overrides[it] ?: defaultConfig, clock, listener)
    }

    /** Snapshots of every breaker created so far, ordered by processor id. */
    public fun snapshots(): List<CircuitBreakerSnapshot> =
        breakers.values.map { it.snapshot() }.sortedBy { it.processorId.value }
}
