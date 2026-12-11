package io.github.sidchi.payments.sample

import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.gateway.PaymentGateway
import io.github.sidchi.payments.idempotency.IdempotentChargeExecutor
import io.github.sidchi.payments.idempotency.IdempotentOutcome

/**
 * The request path of the sample service: idempotency lease, then routed charge.
 *
 * It makes **one** routed attempt per request. Backoff and rescheduling belong to a billing job running the retry
 * engine, not to an HTTP request whose caller is waiting.
 */
internal class ChargeService(
    private val executor: IdempotentChargeExecutor,
    private val router: PaymentGateway,
) {
    /** Charges [request] at most once per idempotency key. Blocks for as long as the processor takes. */
    fun charge(request: ChargeRequest): IdempotentOutcome =
        executor.execute(request) { toCharge, lease ->
            // After a takeover an earlier attempt may have reached the processor: ask before sending again.
            val recorded = if (lease.isTakeover) router.lookup(toCharge.idempotencyKey) else null
            recorded ?: router.charge(toCharge)
        }
}
