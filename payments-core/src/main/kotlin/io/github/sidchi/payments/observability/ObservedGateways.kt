package io.github.sidchi.payments.observability

import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.gateway.GatewayCapabilities
import io.github.sidchi.payments.gateway.PaymentGateway
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.gateway.SuspendPaymentGateway
import kotlin.time.TimeSource
import kotlin.time.toJavaDuration

/**
 * Wraps this gateway so every [PaymentGateway.charge] and [PaymentGateway.lookup] is timed on [timeSource] and
 * reported to [observer] as a [PaymentEvent.GatewayCall].
 *
 * Wrap each processor connection individually (before handing them to a
 * [io.github.sidchi.payments.routing.ProcessorRouter]) to get per-processor latency and outcome metrics. A call that
 * throws — a bug, per the gateway contract — propagates without an event.
 */
public fun PaymentGateway.observed(
    observer: PaymentObserver,
    timeSource: TimeSource = TimeSource.Monotonic,
): PaymentGateway = ObservedGateway(this, observer, timeSource)

/** The [SuspendPaymentGateway] form of [PaymentGateway.observed]. */
public fun SuspendPaymentGateway.observed(
    observer: PaymentObserver,
    timeSource: TimeSource = TimeSource.Monotonic,
): SuspendPaymentGateway = ObservedSuspendGateway(this, observer, timeSource)

private class ObservedGateway(
    private val delegate: PaymentGateway,
    private val observer: PaymentObserver,
    private val timeSource: TimeSource,
) : PaymentGateway {
    override val processorId: ProcessorId get() = delegate.processorId

    override val capabilities: GatewayCapabilities get() = delegate.capabilities

    override fun charge(request: ChargeRequest): ChargeResult =
        observer.timed(processorId, GatewayOperation.CHARGE, request.idempotencyKey, timeSource) {
            delegate.charge(request)
        }

    override fun lookup(idempotencyKey: IdempotencyKey): ChargeResult? =
        observer.timed(processorId, GatewayOperation.LOOKUP, idempotencyKey, timeSource) {
            delegate.lookup(idempotencyKey)
        }

    override fun toString(): String = "$delegate.observed()"
}

private class ObservedSuspendGateway(
    private val delegate: SuspendPaymentGateway,
    private val observer: PaymentObserver,
    private val timeSource: TimeSource,
) : SuspendPaymentGateway {
    override val processorId: ProcessorId get() = delegate.processorId

    override val capabilities: GatewayCapabilities get() = delegate.capabilities

    override suspend fun charge(request: ChargeRequest): ChargeResult =
        observer.timed(processorId, GatewayOperation.CHARGE, request.idempotencyKey, timeSource) {
            delegate.charge(request)
        }

    override suspend fun lookup(idempotencyKey: IdempotencyKey): ChargeResult? =
        observer.timed(processorId, GatewayOperation.LOOKUP, idempotencyKey, timeSource) {
            delegate.lookup(idempotencyKey)
        }

    override fun toString(): String = "$delegate.observed()"
}

/** Runs [call], then reports its result and duration. Inline so [call] may suspend. */
private inline fun <R : ChargeResult?> PaymentObserver.timed(
    processorId: ProcessorId,
    operation: GatewayOperation,
    idempotencyKey: IdempotencyKey,
    timeSource: TimeSource,
    call: () -> R,
): R {
    val start = timeSource.markNow()
    val result = call()
    val latency = start.elapsedNow().toJavaDuration()
    emitSafely(PaymentEvent.GatewayCall(processorId, operation, idempotencyKey, result, latency))
    return result
}
