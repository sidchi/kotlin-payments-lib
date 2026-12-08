package io.github.sidchi.payments.observability

import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.retry.Attempt
import io.github.sidchi.payments.retry.RetryDecision
import io.github.sidchi.payments.retry.RetryOutcome
import io.github.sidchi.payments.routing.CircuitTransition
import io.github.sidchi.payments.routing.RoutingOutcome
import java.time.Duration

/** Which [io.github.sidchi.payments.gateway.PaymentGateway] call a [PaymentEvent.GatewayCall] measured. */
public enum class GatewayOperation {
    /** A charge sent to the processor. */
    CHARGE,

    /** A lookup of an earlier charge by idempotency key. */
    LOOKUP,
}

/**
 * Something observable happened inside the library: a processor was called, a retry was decided, a charge was routed,
 * a circuit breaker changed state.
 *
 * Events carry identifiers, normalized outcomes and timings — never card numbers, tokens or amounts beyond what a
 * [ChargeResult] already holds — so they are safe to log. A [PaymentObserver] turns them into logs and metrics.
 *
 * The hierarchy is sealed so observers can `when` over it exhaustively and the compiler flags a new event type.
 */
public sealed interface PaymentEvent {
    /**
     * One call to a processor connection, timed by an observed gateway ([observed]).
     *
     * [result] is `null` only for a [GatewayOperation.LOOKUP] that found no record of the key.
     */
    public data class GatewayCall(
        /** The connection called. */
        public val processorId: ProcessorId,
        /** Charge or lookup. */
        public val operation: GatewayOperation,
        /** Key sent or looked up. */
        public val idempotencyKey: IdempotencyKey,
        /** What the processor answered; `null` when a lookup found nothing. */
        public val result: ChargeResult?,
        /** Wall time of the call, measured on a monotonic clock. */
        public val latency: Duration,
    ) : PaymentEvent

    /** A retry engine made an attempt (charge or lookup) and decided what to do next. */
    public data class RetryAttempted(
        /** The run's base key. */
        public val baseKey: IdempotencyKey,
        /** The attempt just recorded in the run's history. */
        public val attempt: Attempt,
        /** Retry after a delay, or stop and why. */
        public val decision: RetryDecision,
    ) : PaymentEvent

    /**
     * A retry engine's `execute` call returned. The run may be finished ([RetryOutcome.Succeeded],
     * [RetryOutcome.GaveUp]) or only paused ([RetryOutcome.Scheduled]).
     */
    public data class RetryExecuted(
        /** What `execute` returned. */
        public val outcome: RetryOutcome,
    ) : PaymentEvent

    /** A [io.github.sidchi.payments.routing.ProcessorRouter] finished routing one charge. */
    public data class Routed(
        /** The result and the path it took, including skipped processors. */
        public val outcome: RoutingOutcome,
    ) : PaymentEvent

    /** A circuit breaker changed state. */
    public data class CircuitTransitioned(
        /** Which breaker, from and to which state, and when. */
        public val transition: CircuitTransition,
    ) : PaymentEvent
}
