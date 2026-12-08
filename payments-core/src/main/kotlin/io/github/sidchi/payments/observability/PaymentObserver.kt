package io.github.sidchi.payments.observability

import io.github.sidchi.payments.routing.CircuitBreakerListener

/**
 * Receives [PaymentEvent]s for logging, metrics or tracing.
 *
 * The library calls observers synchronously on the thread (or coroutine) that did the work, so implementations must be
 * fast, thread-safe and non-blocking: increment a counter, hand a log line to an async appender. An exception thrown by
 * an observer is swallowed — observability must never change the outcome of a payment.
 *
 * Ready-made implementations (Micrometer metrics, SLF4J structured logging) live in the `payments-observability`
 * module, so this core module stays free of those dependencies.
 */
public fun interface PaymentObserver {
    /** Handles one event. */
    public fun onEvent(event: PaymentEvent)

    /** Implementations and combinators. */
    public companion object {
        /** Ignores every event. */
        public val NONE: PaymentObserver = PaymentObserver { }

        /** Forwards each event to all of [observers], in order; one that throws doesn't starve the rest. */
        public fun of(vararg observers: PaymentObserver): PaymentObserver {
            val all = observers.filter { it !== NONE }
            return when (all.size) {
                0 -> NONE
                1 -> all.single()
                else -> PaymentObserver { event -> all.forEach { it.emitSafely(event) } }
            }
        }
    }
}

/**
 * Adapts this observer to a [CircuitBreakerListener], so breaker transitions arrive as
 * [PaymentEvent.CircuitTransitioned]. Pass it to [io.github.sidchi.payments.routing.CircuitBreakerRegistry].
 */
public fun PaymentObserver.asCircuitBreakerListener(): CircuitBreakerListener =
    CircuitBreakerListener { transition -> emitSafely(PaymentEvent.CircuitTransitioned(transition)) }

/** Delivers [event], swallowing anything the observer throws. */
internal fun PaymentObserver.emitSafely(event: PaymentEvent) {
    try {
        onEvent(event)
    } catch (ignored: Exception) {
        // Deliberately dropped: a broken metrics or logging backend must not fail, retry or double a charge.
    }
}
