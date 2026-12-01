package io.github.sidchi.payments.retry

import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.Currency
import io.github.sidchi.payments.domain.Decline
import io.github.sidchi.payments.domain.DeclineReason
import io.github.sidchi.payments.domain.FailureReason
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.domain.Money
import io.github.sidchi.payments.gateway.GatewayCapabilities
import io.github.sidchi.payments.gateway.PaymentGateway
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.github.sidchi.payments.time.Sleeper
import java.time.Duration
import java.time.Instant

/** Builds a result for whatever key an attempt uses. */
internal typealias Outcome = (IdempotencyKey) -> ChargeResult

internal val approve: Outcome = { key ->
    ChargeResult.Approved(key, "ch_synthetic_$key", Money.of("19.99", Currency.USD))
}

internal fun decline(reason: DeclineReason): Outcome = { key -> ChargeResult.Declined(key, Decline(reason)) }

internal fun fail(reason: FailureReason): Outcome = { key -> ChargeResult.Failed(key, reason) }

internal val unavailable: Outcome = fail(FailureReason.PROCESSOR_UNAVAILABLE)
internal val timedOut: Outcome = fail(FailureReason.TIMEOUT)

/**
 * A run whose attempts produced [outcomes] in order, each under the key [RetryHistory.nextKey] gives it, starting at
 * [start] and [spacing] apart.
 */
internal fun runOf(
    vararg outcomes: Outcome,
    baseKey: IdempotencyKey = IdempotencyKey("sub_synthetic_1:renewal:2026-12"),
    start: Instant = MutableClock.DEFAULT_START,
    spacing: Duration = Duration.ofSeconds(1),
): RetryHistory = outcomes.foldIndexed(RetryHistory.start(baseKey)) { index, history, outcome ->
    val key = history.nextKey
    history.plus(Attempt(index + 1, key, start.plus(spacing.multipliedBy(index.toLong())), outcome(key)))
}

/**
 * A gateway that answers [charge] calls from a script, one entry per call, and [lookup] calls from [recorded].
 * Records every request it sees.
 */
internal class ScriptedGateway(vararg script: Outcome) : PaymentGateway {
    private val remaining = ArrayDeque(script.toList())
    val charges = mutableListOf<ChargeRequest>()
    val lookups = mutableListOf<IdempotencyKey>()
    val recorded = mutableMapOf<IdempotencyKey, ChargeResult>()

    override val processorId: ProcessorId = ProcessorId("scripted")
    override val capabilities: GatewayCapabilities = GatewayCapabilities.all()

    override fun charge(request: ChargeRequest): ChargeResult {
        charges += request
        val outcome = checkNotNull(remaining.removeFirstOrNull()) { "Script exhausted after ${charges.size - 1} calls" }
        return outcome(request.idempotencyKey)
    }

    override fun lookup(idempotencyKey: IdempotencyKey): ChargeResult? {
        lookups += idempotencyKey
        return recorded[idempotencyKey]
    }
}

/** Advances [clock] instead of sleeping, and records every wait. */
internal class ClockSleeper(private val clock: MutableClock) : Sleeper {
    val waits = mutableListOf<Duration>()

    override fun sleep(duration: Duration) {
        waits += duration
        clock.advance(duration)
    }
}
