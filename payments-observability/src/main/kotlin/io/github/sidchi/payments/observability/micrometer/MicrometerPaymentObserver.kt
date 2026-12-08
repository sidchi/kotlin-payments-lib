package io.github.sidchi.payments.observability.micrometer

import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.observability.EventLabels
import io.github.sidchi.payments.observability.PaymentEvent
import io.github.sidchi.payments.observability.PaymentObserver
import io.github.sidchi.payments.retry.RetryDecision
import io.github.sidchi.payments.retry.RetryOutcome
import io.github.sidchi.payments.routing.CircuitState
import io.github.sidchi.payments.routing.CircuitTransition
import io.github.sidchi.payments.routing.RouteStep
import io.github.sidchi.payments.routing.RoutingOutcome
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.DistributionSummary
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Turns [PaymentEvent]s into Micrometer meters. With the default [prefix], the meters are:
 *
 * | Meter | Type | Tags |
 * |---|---|---|
 * | `payments.gateway.calls` | timer | `processor`, `operation`, `outcome`, `reason` |
 * | `payments.retry.attempts` | counter | `source`, `outcome`, `decision`, `category` |
 * | `payments.retry.backoff` | timer | `category` |
 * | `payments.retry.runs` | counter | `result`, `stop_reason` |
 * | `payments.retry.run.attempts` | distribution summary | `result` (finished runs only) |
 * | `payments.router.routes` | counter | `processor`, `outcome`, `cascaded` |
 * | `payments.router.skips` | counter | `processor`, `reason` |
 * | `payments.circuit.transitions` | counter | `processor`, `from`, `to` |
 * | `payments.circuit.state` | gauge | `processor` (0 closed, 1 half-open, 2 open) |
 *
 * Every tag value comes from a closed set (processor ids, enum names, normalized decline reasons), never from
 * idempotency keys or customer data, so cardinality stays bounded. Exported to Prometheus the names become
 * `payments_gateway_calls_seconds_bucket`, `payments_retry_attempts_total` and so on; the sample Grafana dashboard in
 * `observability/grafana/` is built on those.
 *
 * A breaker's state gauge appears at its first transition; until then the breaker is closed.
 *
 * @param latencyHistograms publish `payments.gateway.calls` as a percentile histogram, so p99 can be aggregated
 *   across instances (`histogram_quantile` in Prometheus). Costs one time series per bucket per tag combination.
 */
public class MicrometerPaymentObserver(
    private val registry: MeterRegistry,
    private val prefix: String = DEFAULT_PREFIX,
    private val latencyHistograms: Boolean = true,
) : PaymentObserver {
    private val circuitStates = ConcurrentHashMap<ProcessorId, AtomicInteger>()

    override fun onEvent(event: PaymentEvent) {
        when (event) {
            is PaymentEvent.GatewayCall -> recordGatewayCall(event)
            is PaymentEvent.RetryAttempted -> recordRetryAttempt(event)
            is PaymentEvent.RetryExecuted -> recordRetryRun(event.outcome)
            is PaymentEvent.Routed -> recordRoute(event.outcome)
            is PaymentEvent.CircuitTransitioned -> recordTransition(event.transition)
        }
    }

    private fun recordGatewayCall(event: PaymentEvent.GatewayCall) {
        Timer.builder("$prefix.gateway.calls")
            .description("Processor calls by connection, operation and normalized outcome")
            .tag(PROCESSOR, event.processorId.value)
            .tag("operation", EventLabels.of(event.operation))
            .tag(OUTCOME, EventLabels.outcome(event.result))
            .tag("reason", EventLabels.reason(event.result))
            .publishPercentileHistogram(latencyHistograms)
            .register(registry)
            .record(event.latency)
    }

    private fun recordRetryAttempt(event: PaymentEvent.RetryAttempted) {
        val retry = event.decision as? RetryDecision.Retry
        Counter.builder("$prefix.retry.attempts")
            .description("Attempts made by retry engines, by result and what the policy decided next")
            .tag("source", EventLabels.of(event.attempt.source))
            .tag(OUTCOME, EventLabels.outcome(event.attempt.result))
            .tag("decision", if (retry != null) "retry" else "stop")
            .tag(CATEGORY, retry?.category?.let(EventLabels::of) ?: EventLabels.NONE)
            .register(registry)
            .increment()
        if (retry != null) {
            Timer.builder("$prefix.retry.backoff")
                .description("Backoff chosen before the next attempt, jitter included")
                .tag(CATEGORY, EventLabels.of(retry.category))
                .register(registry)
                .record(retry.delay)
        }
    }

    private fun recordRetryRun(outcome: RetryOutcome) {
        val result = EventLabels.runResult(outcome)
        Counter.builder("$prefix.retry.runs")
            .description("Retry engine executions by how they ended; scheduled runs resume later")
            .tag("result", result)
            .tag("stop_reason", outcome.history.stopReason?.let(EventLabels::of) ?: EventLabels.NONE)
            .register(registry)
            .increment()
        if (outcome.history.isFinished) {
            DistributionSummary.builder("$prefix.retry.run.attempts")
                .description("Attempts a finished retry run took, lookups included")
                .tag("result", result)
                .register(registry)
                .record(outcome.history.attempts.size.toDouble())
        }
    }

    private fun recordRoute(outcome: RoutingOutcome) {
        Counter.builder("$prefix.router.routes")
            .description("Routed charges by the processor that produced the result, and whether they cascaded")
            .tag(PROCESSOR, outcome.processorId?.value ?: EventLabels.NONE)
            .tag(OUTCOME, EventLabels.outcome(outcome.result))
            .tag("cascaded", outcome.cascaded.toString())
            .register(registry)
            .increment()
        outcome.steps.filterIsInstance<RouteStep.Skipped>().forEach { skipped ->
            Counter.builder("$prefix.router.skips")
                .description("Processors passed over without a call, by reason")
                .tag(PROCESSOR, skipped.processorId.value)
                .tag("reason", EventLabels.of(skipped.reason))
                .register(registry)
                .increment()
        }
    }

    private fun recordTransition(transition: CircuitTransition) {
        Counter.builder("$prefix.circuit.transitions")
            .description("Circuit breaker state changes")
            .tag(PROCESSOR, transition.processorId.value)
            .tag("from", EventLabels.of(transition.from))
            .tag("to", EventLabels.of(transition.to))
            .register(registry)
            .increment()
        stateHolder(transition.processorId).set(stateCode(transition.to))
    }

    private fun stateHolder(processorId: ProcessorId): AtomicInteger = circuitStates.computeIfAbsent(processorId) {
        // The map keeps the holder strongly reachable; Micrometer's gauge only holds it weakly.
        AtomicInteger(stateCode(CircuitState.CLOSED)).also { holder ->
            Gauge.builder("$prefix.circuit.state", holder) { it.get().toDouble() }
                .description("Circuit breaker state: 0 closed, 1 half-open, 2 open")
                .tag(PROCESSOR, processorId.value)
                .register(registry)
        }
    }

    private fun stateCode(state: CircuitState): Int = when (state) {
        CircuitState.CLOSED -> 0
        CircuitState.HALF_OPEN -> 1
        CircuitState.OPEN -> 2
    }

    /** Defaults. */
    public companion object {
        /** Prefix of every meter name. */
        public const val DEFAULT_PREFIX: String = "payments"

        private const val PROCESSOR = "processor"
        private const val OUTCOME = "outcome"
        private const val CATEGORY = "category"
    }
}
