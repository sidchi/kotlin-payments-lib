package io.github.sidchi.payments.observability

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
import io.github.sidchi.payments.retry.ExponentialBackoff
import io.github.sidchi.payments.retry.Jitter
import io.github.sidchi.payments.retry.RetryPolicy
import io.github.sidchi.payments.routing.CircuitBreakerConfig
import java.time.Duration

/** Synthetic results and processors for observer tests. No real card or customer data. */
internal object Samples {
    val meridian = ProcessorId("meridian-us")
    val tessera = ProcessorId("tessera-eu")

    val approve: (IdempotencyKey) -> ChargeResult = { key ->
        ChargeResult.Approved(key, "ch_synthetic_$key", Money.of("19.99", Currency.USD))
    }
    val insufficientFunds: (IdempotencyKey) -> ChargeResult = { key ->
        ChargeResult.Declined(key, Decline(DeclineReason.InsufficientFunds, rawCode = "51"))
    }
    val expiredCard: (IdempotencyKey) -> ChargeResult = { key ->
        ChargeResult.Declined(key, Decline(DeclineReason.ExpiredCard, rawCode = "54"))
    }
    val unavailable: (IdempotencyKey) -> ChargeResult = { key ->
        ChargeResult.Failed(key, FailureReason.PROCESSOR_UNAVAILABLE)
    }
    val timeout: (IdempotencyKey) -> ChargeResult = { key -> ChargeResult.Failed(key, FailureReason.TIMEOUT) }

    /** 100 ms, 200 ms, 400 ms without jitter, so backoff assertions are exact. */
    val fastFailures = RetryPolicy(
        failureBackoff = ExponentialBackoff(Duration.ofMillis(100), Duration.ofSeconds(1), 3, jitter = Jitter.NONE),
    )

    /** Trips on the first failure. */
    val tripOnFirstFailure = CircuitBreakerConfig(
        failureRateThreshold = 1.0,
        slidingWindowSize = 1,
        minimumCalls = 1,
        halfOpenTrialCalls = 1,
    )
}

/** Answers charges from [script] (the last entry repeats) and lookups with `null`. */
internal class ScriptGateway(
    id: ProcessorId,
    private vararg val script: (IdempotencyKey) -> ChargeResult,
) : PaymentGateway {
    private var calls = 0

    override val processorId: ProcessorId = id
    override val capabilities: GatewayCapabilities = GatewayCapabilities.all()

    override fun charge(request: ChargeRequest): ChargeResult =
        script[minOf(calls++, script.lastIndex)](request.idempotencyKey)

    override fun lookup(idempotencyKey: IdempotencyKey): ChargeResult? = null
}
