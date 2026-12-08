package io.github.sidchi.payments.gateway

import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.IdempotencyKey
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/**
 * The coroutine form of [PaymentGateway]: the same contract (never throw for processor outcomes, forward the
 * idempotency key, be thread-safe), with suspending calls so a non-blocking HTTP client doesn't park a thread per
 * in-flight charge.
 *
 * ### Cancellation
 *
 * Cancelling a coroutine can't recall a request that has reached the processor; the charge may still be approved.
 * Implementations should therefore let an in-flight [charge] finish and return its result (run it `NonCancellable`)
 * rather than abandon it: the caller then records a real outcome instead of an unknown one, and the coroutine is still
 * cancelled at its next suspension point. [lookup] creates nothing, so it may be cancelled freely.
 *
 * Wrap an existing blocking adapter with [asSuspending].
 */
public interface SuspendPaymentGateway {
    /** Which processor connection this is. */
    public val processorId: ProcessorId

    /** Currencies, card brands and wallets this connection accepts. */
    public val capabilities: GatewayCapabilities

    /** Attempts [request] once; see [PaymentGateway.charge]. */
    public suspend fun charge(request: ChargeRequest): ChargeResult

    /** Asks the processor about an earlier request; see [PaymentGateway.lookup]. */
    public suspend fun lookup(idempotencyKey: IdempotencyKey): ChargeResult?
}

/**
 * Exposes this blocking gateway as a [SuspendPaymentGateway] whose calls run on [dispatcher] (by default
 * [Dispatchers.IO], which is sized for blocking I/O).
 *
 * Charges run `NonCancellable`: once started, a charge completes and its result is returned even if the caller is
 * cancelled meanwhile (see [SuspendPaymentGateway]). Lookups run interruptibly, so cancelling one interrupts the
 * blocked thread.
 */
public fun PaymentGateway.asSuspending(dispatcher: CoroutineDispatcher = Dispatchers.IO): SuspendPaymentGateway =
    BlockingGatewayAdapter(this, dispatcher)

private class BlockingGatewayAdapter(
    private val delegate: PaymentGateway,
    private val dispatcher: CoroutineDispatcher,
) : SuspendPaymentGateway {
    override val processorId: ProcessorId get() = delegate.processorId

    override val capabilities: GatewayCapabilities get() = delegate.capabilities

    // NonCancellable must be the *outer* context: withContext(dispatcher) hands its result back to the caller's
    // dispatcher with a cancellation check, which would discard a completed charge's result if the caller's job had
    // been cancelled meanwhile. Inside NonCancellable that check sees a job that is never cancelled.
    override suspend fun charge(request: ChargeRequest): ChargeResult =
        withContext(NonCancellable) { withContext(dispatcher) { delegate.charge(request) } }

    override suspend fun lookup(idempotencyKey: IdempotencyKey): ChargeResult? =
        withContext(dispatcher) { runInterruptible { delegate.lookup(idempotencyKey) } }

    override fun toString(): String = "$delegate.asSuspending($dispatcher)"
}
