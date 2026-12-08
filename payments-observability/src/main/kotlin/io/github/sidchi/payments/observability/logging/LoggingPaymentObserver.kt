package io.github.sidchi.payments.observability.logging

import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.observability.EventLabels
import io.github.sidchi.payments.observability.PaymentEvent
import io.github.sidchi.payments.observability.PaymentObserver
import io.github.sidchi.payments.retry.RetryDecision
import io.github.sidchi.payments.retry.RetryOutcome
import io.github.sidchi.payments.routing.CircuitState
import io.github.sidchi.payments.routing.RouteStep
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import org.slf4j.spi.LoggingEventBuilder

/**
 * Writes [PaymentEvent]s as structured log lines through the SLF4J 2 fluent API.
 *
 * Each line has a short human-readable message plus key-value pairs (`event`, `processor`, `outcome`, `reason`,
 * `latency_ms`, …) that a JSON encoder such as logstash-logback-encoder emits as fields, so logs can be queried the
 * same way the metrics are sliced: the labels match the Micrometer observer's tags.
 *
 * Levels follow what an on-call engineer needs to see: processor failures, given-up runs and circuits opening are
 * `WARN`; declines, scheduled retries, cascades and other breaker transitions are `INFO`; approvals and routine stops
 * are `DEBUG`.
 *
 * Only identifiers and normalized outcomes are logged — idempotency keys, processor ids, decline codes — never card
 * data, which the events don't carry. Idempotency keys are the correlation id between a log line, the processor's
 * dashboard and the retry history.
 */
public class LoggingPaymentObserver(
    private val logger: Logger = LoggerFactory.getLogger(DEFAULT_LOGGER_NAME),
) : PaymentObserver {
    override fun onEvent(event: PaymentEvent) {
        when (event) {
            is PaymentEvent.GatewayCall -> logGatewayCall(event)
            is PaymentEvent.RetryAttempted -> logRetryAttempt(event)
            is PaymentEvent.RetryExecuted -> logRetryRun(event.outcome)
            is PaymentEvent.Routed -> logRoute(event)
            is PaymentEvent.CircuitTransitioned -> logTransition(event)
        }
    }

    private fun logGatewayCall(event: PaymentEvent.GatewayCall) {
        val result = event.result
        val level = when (result) {
            is ChargeResult.Failed -> Level.WARN
            is ChargeResult.Declined -> Level.INFO
            is ChargeResult.Approved, null -> Level.DEBUG
        }
        val outcome = EventLabels.outcome(result)
        val reason = EventLabels.reason(result)
        val operation = EventLabels.of(event.operation)
        val latencyMs = event.latency.toMillis()
        log(level, { "$operation ${event.processorId} $outcome${describe(reason)} in $latencyMs ms" }) {
            addKeyValue(EVENT, "gateway_call")
            addKeyValue(PROCESSOR, event.processorId.value)
            addKeyValue("operation", operation)
            addKeyValue(IDEMPOTENCY_KEY, event.idempotencyKey.value)
            addKeyValue(OUTCOME, outcome)
            addKeyValue(REASON, reason)
            (result as? ChargeResult.Declined)?.decline?.rawCode?.let { addKeyValue("raw_code", it) }
            addKeyValue("latency_ms", latencyMs)
        }
    }

    private fun logRetryAttempt(event: PaymentEvent.RetryAttempted) {
        val attempt = event.attempt
        val outcome = EventLabels.outcome(attempt.result)
        val reason = EventLabels.reason(attempt.result)
        val subject = "attempt ${attempt.number} for ${event.baseKey} $outcome${describe(reason)}"
        when (val decision = event.decision) {
            is RetryDecision.Retry -> log(Level.INFO, { "$subject; retrying in ${decision.delay.toMillis()} ms" }) {
                attemptFields(event, outcome, reason)
                addKeyValue("decision", "retry")
                addKeyValue("category", EventLabels.of(decision.category))
                addKeyValue("delay_ms", decision.delay.toMillis())
            }
            is RetryDecision.Stop -> log(Level.DEBUG, { "$subject; stopping (${EventLabels.of(decision.reason)})" }) {
                attemptFields(event, outcome, reason)
                addKeyValue("decision", "stop")
                addKeyValue(STOP_REASON, EventLabels.of(decision.reason))
            }
        }
    }

    private fun LoggingEventBuilder.attemptFields(event: PaymentEvent.RetryAttempted, outcome: String, reason: String) {
        addKeyValue(EVENT, "retry_attempt")
        addKeyValue(BASE_KEY, event.baseKey.value)
        addKeyValue("attempt", event.attempt.number)
        addKeyValue(IDEMPOTENCY_KEY, event.attempt.idempotencyKey.value)
        addKeyValue("source", EventLabels.of(event.attempt.source))
        addKeyValue(OUTCOME, outcome)
        addKeyValue(REASON, reason)
    }

    private fun logRetryRun(outcome: RetryOutcome) {
        val history = outcome.history
        val attempts = history.attempts.size
        val stopReason = history.stopReason?.let(EventLabels::of) ?: EventLabels.NONE
        val (level, message) = when (outcome) {
            is RetryOutcome.Succeeded ->
                Level.INFO to "retry run ${history.baseKey} succeeded after $attempts attempt(s)"
            is RetryOutcome.GaveUp ->
                Level.WARN to "retry run ${history.baseKey} gave up ($stopReason) after $attempts attempt(s)"
            is RetryOutcome.Scheduled ->
                Level.INFO to "retry run ${history.baseKey} scheduled to resume at ${outcome.nextAttemptAt}"
        }
        log(level, { message }) {
            addKeyValue(EVENT, "retry_run")
            addKeyValue(BASE_KEY, history.baseKey.value)
            addKeyValue("result", EventLabels.runResult(outcome))
            addKeyValue(STOP_REASON, stopReason)
            addKeyValue("attempts", attempts)
            if (outcome is RetryOutcome.Scheduled) addKeyValue("next_attempt_at", outcome.nextAttemptAt.toString())
        }
    }

    private fun logRoute(event: PaymentEvent.Routed) {
        val routed = event.outcome
        val processor = routed.processorId?.value ?: EventLabels.NONE
        val outcome = EventLabels.outcome(routed.result)
        val skipped = routed.steps.filterIsInstance<RouteStep.Skipped>()
            .joinToString(",") { "${it.processorId}:${EventLabels.of(it.reason)}" }
        // A cascade, or no processor at all, is worth seeing at INFO; a plain first-choice route is not.
        val level = if (routed.cascaded || routed.processorId == null) Level.INFO else Level.DEBUG
        val via = if (routed.cascaded) " after trying ${routed.attempts.size} processors" else ""
        log(level, { "routed ${routed.result.idempotencyKey} to $processor: $outcome$via" }) {
            addKeyValue(EVENT, "route")
            addKeyValue(IDEMPOTENCY_KEY, routed.result.idempotencyKey.value)
            addKeyValue(PROCESSOR, processor)
            addKeyValue(OUTCOME, outcome)
            addKeyValue("cascaded", routed.cascaded)
            addKeyValue("processors_tried", routed.attempts.size)
            if (skipped.isNotEmpty()) addKeyValue("skipped", skipped)
        }
    }

    private fun logTransition(event: PaymentEvent.CircuitTransitioned) {
        val transition = event.transition
        val level = if (transition.to == CircuitState.OPEN) Level.WARN else Level.INFO
        val from = EventLabels.of(transition.from)
        val to = EventLabels.of(transition.to)
        log(level, { "circuit for ${transition.processorId} $from -> $to" }) {
            addKeyValue(EVENT, "circuit_transition")
            addKeyValue(PROCESSOR, transition.processorId.value)
            addKeyValue("from", from)
            addKeyValue("to", to)
        }
    }

    /** Builds and emits one event, skipping all the work when [level] is disabled. */
    private inline fun log(level: Level, message: () -> String, fields: LoggingEventBuilder.() -> Unit) {
        if (!logger.isEnabledForLevel(level)) return
        logger.atLevel(level).setMessage(message()).apply(fields).log()
    }

    private fun describe(reason: String): String = if (reason == EventLabels.NONE) "" else " ($reason)"

    /** Defaults. */
    public companion object {
        /** Logger used when none is given. */
        public const val DEFAULT_LOGGER_NAME: String = "io.github.sidchi.payments"

        private const val EVENT = "event"
        private const val PROCESSOR = "processor"
        private const val IDEMPOTENCY_KEY = "idempotency_key"
        private const val BASE_KEY = "base_key"
        private const val OUTCOME = "outcome"
        private const val REASON = "reason"
        private const val STOP_REASON = "stop_reason"
    }
}
