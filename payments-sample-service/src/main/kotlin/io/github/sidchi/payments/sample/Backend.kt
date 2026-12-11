package io.github.sidchi.payments.sample

import io.github.sidchi.payments.gateway.PaymentGateway
import io.github.sidchi.payments.gateway.mock.FaultRates
import io.github.sidchi.payments.gateway.mock.LatencyModel
import io.github.sidchi.payments.gateway.mock.MockProcessorConfig
import io.github.sidchi.payments.gateway.mock.MockProcessors
import io.github.sidchi.payments.idempotency.IdempotentChargeExecutor
import io.github.sidchi.payments.idempotency.InMemoryIdempotencyStore
import io.github.sidchi.payments.observability.asCircuitBreakerListener
import io.github.sidchi.payments.observability.micrometer.MicrometerPaymentObserver
import io.github.sidchi.payments.observability.observed
import io.github.sidchi.payments.routing.CircuitBreakerRegistry
import io.github.sidchi.payments.routing.ProcessorRouter
import io.micrometer.core.instrument.MeterRegistry
import java.time.Clock
import java.time.Duration

/**
 * Wires the library together: observed processors behind a router with a circuit breaker each, behind an in-memory
 * idempotency store, all reporting to [metrics].
 *
 * The store keeps every key for the life of the process, which suits a load test of a few minutes. A real service
 * would use `PostgresIdempotencyStore` and purge old records.
 */
internal fun chargeService(
    processors: List<PaymentGateway>,
    metrics: MeterRegistry,
    clock: Clock = Clock.systemUTC(),
): ChargeService {
    val observer = MicrometerPaymentObserver(metrics)
    val router = ProcessorRouter(
        routes = processors.map { it.observed(observer) },
        breakers = CircuitBreakerRegistry(clock = clock, listener = observer.asCircuitBreakerListener()),
        observer = observer,
    )
    return ChargeService(IdempotentChargeExecutor(InMemoryIdempotencyStore(clock)), router)
}

/**
 * The processor behavior the load test runs against. Synthetic, chosen so that the latency the processors alone
 * contribute can be worked out by hand and compared with what the load test measures:
 *
 * - 98% of calls take 40-120 ms (uniform) and 2% take 300-800 ms, so the model's p50 is about 81 ms, its p99 about
 *   550 ms and its mean about 90 ms.
 * - 8% of charges are declined.
 * - The primary (Meridian) also answers 503 to 1% of calls, which cascade to Tessera, and drops 0.2% of connections,
 *   which leaves the outcome unknown.
 */
internal object LoadTestModel {
    private val LATENCY = LatencyModel.Spiky(
        base = LatencyModel.Uniform(Duration.ofMillis(40), Duration.ofMillis(120)),
        spike = LatencyModel.Uniform(Duration.ofMillis(300), Duration.ofMillis(800)),
        spikeProbability = 0.02,
    )
    private val TIMEOUT = Duration.ofSeconds(2)
    private const val DECLINE_RATE = 0.08

    fun processors(): List<PaymentGateway> = listOf(
        MockProcessors.meridian(
            config = MockProcessorConfig(
                capabilities = MockProcessors.MERIDIAN_CAPABILITIES,
                latency = LATENCY,
                timeout = TIMEOUT,
                faults = FaultRates(unavailable = 0.01, networkError = 0.002),
                declineRate = DECLINE_RATE,
            ),
        ),
        MockProcessors.tessera(
            config = MockProcessorConfig(
                capabilities = MockProcessors.TESSERA_CAPABILITIES,
                latency = LATENCY,
                timeout = TIMEOUT,
                declineRate = DECLINE_RATE,
            ),
        ),
    )
}
