package io.github.sidchi.payments.examples

import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.gateway.PaymentGateway
import io.github.sidchi.payments.gateway.mock.FaultRates
import io.github.sidchi.payments.gateway.mock.MockProcessorConfig
import io.github.sidchi.payments.gateway.mock.MockProcessors
import io.github.sidchi.payments.idempotency.IdempotentChargeExecutor
import io.github.sidchi.payments.idempotency.IdempotentOutcome
import io.github.sidchi.payments.idempotency.InMemoryIdempotencyStore
import io.github.sidchi.payments.retry.RetryEngine
import io.github.sidchi.payments.retry.RetryOutcome
import io.github.sidchi.payments.retry.RetryPolicy
import io.github.sidchi.payments.routing.ProcessorRouter
import io.github.sidchi.payments.routing.RoutingOutcome
import io.github.sidchi.payments.time.Sleeper
import java.time.Clock

/**
 * The library's layers wired together the way a renewal service would use them:
 *
 * ```
 * IdempotentChargeExecutor -> ProcessorRouter -> [Meridian (down), Tessera]
 * RetryEngine              -> ProcessorRouter
 * ```
 *
 * Meridian, the preferred processor, is configured to answer 503 to every call, so a charge with an ordinary
 * token shows the router cascading to Tessera. The mock processors' magic tokens force an outcome and skip those
 * random draws, so a charge with one is answered by Meridian.
 *
 * Processor latency is not simulated ([Sleeper] is a no-op), so the examples run instantly.
 */
public class RenewalExample(private val clock: Clock = Clock.systemUTC()) {
    private val noSleep = Sleeper { }

    private val meridianIsDown = MockProcessors.meridian(
        config = MockProcessorConfig(
            capabilities = MockProcessors.MERIDIAN_CAPABILITIES,
            faults = FaultRates(unavailable = 1.0),
        ),
        sleeper = noSleep,
    )
    private val tessera = MockProcessors.tessera(sleeper = noSleep)

    private val router = ProcessorRouter(routes = listOf<PaymentGateway>(meridianIsDown, tessera))
    private val executor = IdempotentChargeExecutor(InMemoryIdempotencyStore(clock))
    private val engine = RetryEngine(gateway = router, policy = RetryPolicy(), clock = clock, sleeper = noSleep)

    /** One routed attempt. The step list shows Meridian failing and Tessera approving. */
    public fun route(request: ChargeRequest): RoutingOutcome = router.route(request)

    /**
     * One routed attempt under an idempotency lease: sending [request] again with the same key replays the first
     * result instead of calling a processor.
     */
    public fun chargeOnce(request: ChargeRequest): IdempotentOutcome =
        executor.execute(request) { toCharge, _ -> router.charge(toCharge) }

    /**
     * A full dunning run. A soft decline such as insufficient funds is not retried in-process: the outcome is
     * [RetryOutcome.Scheduled] with the time to resume at and the history to persist.
     */
    public fun dun(request: ChargeRequest): RetryOutcome = engine.execute(request)
}
