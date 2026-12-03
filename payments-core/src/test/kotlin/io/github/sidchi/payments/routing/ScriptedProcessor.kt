package io.github.sidchi.payments.routing

import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.gateway.GatewayCapabilities
import io.github.sidchi.payments.gateway.PaymentGateway
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.retry.Outcome
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A processor connection that answers [charge] from a script (the last entry repeats once the script runs out) and
 * [lookup] from [recorded]. Records every key it is sent or asked about.
 */
internal class ScriptedProcessor(
    id: String,
    vararg script: Outcome,
    override val capabilities: GatewayCapabilities = GatewayCapabilities.all(),
) : PaymentGateway {
    private val script = script.toList()
    val charges: MutableList<IdempotencyKey> = CopyOnWriteArrayList()
    val lookups: MutableList<IdempotencyKey> = CopyOnWriteArrayList()
    val recorded = mutableMapOf<IdempotencyKey, ChargeResult>()

    override val processorId: ProcessorId = ProcessorId(id)

    override fun charge(request: ChargeRequest): ChargeResult {
        charges += request.idempotencyKey
        val outcome = script.getOrElse(charges.size - 1) { script.last() }
        return outcome(request.idempotencyKey)
    }

    override fun lookup(idempotencyKey: IdempotencyKey): ChargeResult? {
        lookups += idempotencyKey
        return recorded[idempotencyKey]
    }
}

/** A breaker config that trips after [calls] consecutive failures and closes after one good probe. */
internal fun tripAfter(calls: Int): CircuitBreakerConfig = CircuitBreakerConfig(
    failureRateThreshold = 1.0,
    slidingWindowSize = calls,
    minimumCalls = calls,
    halfOpenTrialCalls = 1,
)
