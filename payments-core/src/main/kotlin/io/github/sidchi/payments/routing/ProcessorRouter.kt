package io.github.sidchi.payments.routing

import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.FailureReason
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.gateway.GatewayCapabilities
import io.github.sidchi.payments.gateway.PaymentGateway
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.observability.PaymentEvent
import io.github.sidchi.payments.observability.PaymentObserver
import io.github.sidchi.payments.observability.emitSafely

/** Why a [ProcessorRouter] passed over a processor without calling it. */
public enum class SkipReason {
    /** The processor can't take the request's currency, card brand or wallet. */
    UNSUPPORTED,

    /** The processor's circuit breaker refused the call. */
    CIRCUIT_OPEN,

    /** The key has an unresolved attempt at another processor ([RoutePins]). */
    PINNED_ELSEWHERE,
}

/** One processor's part in a routed charge. */
public sealed interface RouteStep {
    /** The processor this step is about. */
    public val processorId: ProcessorId

    /** The processor was called and answered [result]. */
    public data class Attempted(
        override val processorId: ProcessorId,
        /** What the processor answered. */
        public val result: ChargeResult,
    ) : RouteStep

    /** The processor was not called. */
    public data class Skipped(
        override val processorId: ProcessorId,
        /** Why not. */
        public val reason: SkipReason,
        /** Human-readable detail for logs. */
        public val detail: String,
    ) : RouteStep
}

/** The result of [ProcessorRouter.route], with the path it took. */
public data class RoutingOutcome(
    /** The result to act on (see [ProcessorRouter.route] for which attempt it comes from). */
    public val result: ChargeResult,
    /** The processor that produced [result], or `null` when no processor was called. */
    public val processorId: ProcessorId?,
    /** Every processor considered, in order. */
    public val steps: List<RouteStep>,
) {
    /** Processors actually called. */
    public val attempts: List<RouteStep.Attempted> get() = steps.filterIsInstance<RouteStep.Attempted>()

    /** True when more than one processor was called. */
    public val cascaded: Boolean get() = attempts.size > 1
}

/**
 * Routes a charge across processor connections in preference order: skips processors that can't take the request or
 * whose circuit is open, and cascades to the next one when the [FallbackPolicy] allows it.
 *
 * The router is itself a [PaymentGateway], so it drops in wherever one processor did — most usefully under a
 * [io.github.sidchi.payments.retry.RetryEngine]. The two layers split the work: the router handles *where* (seconds of
 * failover inside one attempt), the retry engine handles *when* (backoff and scheduling across attempts).
 *
 * ### Double-charge safety
 *
 * Idempotency keys are unique per processor, so the same key sent to two processors can create two charges. The
 * router therefore never moves a key away from a processor that might hold a charge for it:
 *
 * - It only cascades on results with a known outcome ([FallbackPolicy] refuses the rest).
 * - After an unknown outcome (timeout, dropped connection) it pins the key to that processor ([RoutePins]). Later
 *   charges and lookups for the key go only there, even when a preferred processor is healthy again, until that
 *   processor returns an approval or decline.
 * - If a pinned processor's circuit is open, the router fails fast with `PROCESSOR_UNAVAILABLE` instead of failing
 *   over.
 *
 * Every processor gets the caller's key unchanged.
 *
 * For observability, wrap each route with [io.github.sidchi.payments.observability.observed] (per-processor latency
 * and outcomes) and pass an [observer] (routing paths, cascades, skips).
 *
 * Thread-safe when the gateways, [breakers] and [pins] are.
 */
public class ProcessorRouter(
    routes: List<PaymentGateway>,
    /** Breakers for every route; share one registry per process. */
    public val breakers: CircuitBreakerRegistry = CircuitBreakerRegistry(),
    /** Which results cascade to the next processor. */
    public val policy: FallbackPolicy = FallbackPolicy(),
    private val pins: RoutePins = InMemoryRoutePins(),
    override val processorId: ProcessorId = ProcessorId("router"),
    /** Receives a [PaymentEvent.Routed] for every [route]; it can't change an outcome. */
    private val observer: PaymentObserver = PaymentObserver.NONE,
) : PaymentGateway {
    /** Processor connections, most preferred first. */
    public val routes: List<PaymentGateway> = routes.toList()

    private val byId: Map<ProcessorId, PaymentGateway> = this.routes.associateBy { it.processorId }

    init {
        require(this.routes.isNotEmpty()) { "A router needs at least one processor" }
        require(byId.size == this.routes.size) {
            "Processor ids must be unique: ${this.routes.map { it.processorId }}"
        }
    }

    /**
     * Union of the routes' capabilities: what *some* route accepts. A request inside the union can still be
     * unsupported (one route has the currency, another the card brand); [route] then answers `INVALID_REQUEST`.
     */
    override val capabilities: GatewayCapabilities = GatewayCapabilities(
        presentmentCurrencies = this.routes.flatMap { it.capabilities.presentmentCurrencies }.toSet(),
        settlementCurrencies = this.routes.flatMap { it.capabilities.settlementCurrencies }.toSet(),
        cardBrands = this.routes.flatMap { it.capabilities.cardBrands }.toSet(),
        wallets = this.routes.flatMap { it.capabilities.wallets }.toSet(),
    )

    /** Routes [request] and returns only the result. */
    override fun charge(request: ChargeRequest): ChargeResult = route(request).result

    /**
     * Routes [request]: walks the routes (or only the pinned one), calls at most
     * [FallbackPolicy.maxProcessorsAttempted] of them, and stops at the first result the policy doesn't cascade.
     *
     * The returned result is the last attempt's, with one exception: when the last attempt failed with a known
     * outcome (say a 503) after an earlier processor gave an issuer decline, the decline is returned. It carries more
     * information, and it makes a retry engine move to a fresh key and the decline's own backoff.
     *
     * When no processor was called, the result is `Failed(INVALID_REQUEST)` if every route was unsupported and
     * `Failed(PROCESSOR_UNAVAILABLE)` otherwise.
     */
    public fun route(request: ChargeRequest): RoutingOutcome {
        val key = request.idempotencyKey
        val pinned = pins.pinnedTo(key)
        val steps = mutableListOf<RouteStep>()
        val candidates = if (pinned == null) {
            routes
        } else {
            routes.filter { it.processorId == pinned }.also { pinnedOnly ->
                routes.filter { it !in pinnedOnly }.forEach {
                    steps += RouteStep.Skipped(it.processorId, SkipReason.PINNED_ELSEWHERE, "key is pinned to $pinned")
                }
            }
        }

        val remaining = candidates.iterator()
        var attempted = 0
        var done = false
        while (!done && attempted < policy.maxProcessorsAttempted && remaining.hasNext()) {
            val step = consider(remaining.next(), request)
            steps += step
            if (step is RouteStep.Attempted) {
                attempted++
                updatePin(key, step)
                done = !policy.shouldCascade(step.result)
            }
        }
        return conclude(key, steps).also { observer.emitSafely(PaymentEvent.Routed(it)) }
    }

    /**
     * Looks [idempotencyKey] up at the processor it is pinned to, or at every route when it isn't pinned.
     *
     * Unpinned, an approval anywhere wins over a decline, since a cascade can leave a decline at one processor and an
     * approval at the next. A decision found for a pinned key resolves it and removes the pin.
     */
    override fun lookup(idempotencyKey: IdempotencyKey): ChargeResult? {
        val pinned = pins.pinnedTo(idempotencyKey)
        val candidates = if (pinned == null) routes else listOfNotNull(byId[pinned])
        val decisions = candidates.mapNotNull { gateway ->
            gateway.lookup(idempotencyKey)?.takeIf { it !is ChargeResult.Failed }
        }
        val found = decisions.firstOrNull { it is ChargeResult.Approved } ?: decisions.lastOrNull()
        if (found != null && pinned != null) pins.unpin(idempotencyKey)
        return found
    }

    private fun consider(gateway: PaymentGateway, request: ChargeRequest): RouteStep {
        val id = gateway.processorId
        val unsupported = gateway.capabilities.unsupportedReason(request)
        val breaker = breakers.breakerFor(id)
        val permit = if (unsupported == null) breaker.tryAcquire() else null
        return when {
            unsupported != null -> RouteStep.Skipped(id, SkipReason.UNSUPPORTED, unsupported)
            permit == null -> RouteStep.Skipped(id, SkipReason.CIRCUIT_OPEN, "circuit for $id is ${breaker.state}")
            else -> RouteStep.Attempted(id, callThrough(gateway, breaker, permit, request))
        }
    }

    private fun callThrough(
        gateway: PaymentGateway,
        breaker: CircuitBreaker,
        permit: CircuitPermit,
        request: ChargeRequest,
    ): ChargeResult {
        // IGNORED unless the call returns: an exception is a bug, not processor health, but must free the permit.
        var signal = HealthSignal.IGNORED
        try {
            return gateway.charge(request).also { signal = HealthSignal.of(it) }
        } finally {
            breaker.record(permit, signal)
        }
    }

    private fun updatePin(key: IdempotencyKey, step: RouteStep.Attempted) {
        when (val result = step.result) {
            is ChargeResult.Approved, is ChargeResult.Declined -> pins.unpin(key)
            is ChargeResult.Failed -> if (!result.reason.outcomeKnown) pins.pin(key, step.processorId)
        }
    }

    private fun conclude(key: IdempotencyKey, steps: List<RouteStep>): RoutingOutcome {
        val attempts = steps.filterIsInstance<RouteStep.Attempted>()
        val last = attempts.lastOrNull()
            ?: return RoutingOutcome(noProcessorCalled(key, steps), processorId = null, steps = steps)
        val lastFailedKnown = (last.result as? ChargeResult.Failed)?.reason?.outcomeKnown == true
        val earlierDecline = attempts.lastOrNull { it.result is ChargeResult.Declined }
        val chosen = if (lastFailedKnown && earlierDecline != null) earlierDecline else last
        return RoutingOutcome(chosen.result, chosen.processorId, steps)
    }

    private fun noProcessorCalled(key: IdempotencyKey, steps: List<RouteStep>): ChargeResult.Failed {
        val skipped = steps.filterIsInstance<RouteStep.Skipped>()
        val reason = if (skipped.isNotEmpty() && skipped.all { it.reason == SkipReason.UNSUPPORTED }) {
            FailureReason.INVALID_REQUEST
        } else {
            FailureReason.PROCESSOR_UNAVAILABLE
        }
        val detail = skipped.joinToString("; ") { "${it.processorId}: ${it.detail}" }.ifEmpty { "no route" }
        return ChargeResult.Failed(key, reason, "No processor called ($detail)")
    }
}
