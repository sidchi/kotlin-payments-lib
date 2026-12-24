package io.github.sidchi.payments.routing

import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.gateway.ProcessorId
import java.util.concurrent.ConcurrentHashMap

/**
 * Remembers which processor holds an **unresolved** attempt for an idempotency key.
 *
 * When a processor times out, the charge may exist there. Until that processor gives a decision for the key (approval
 * or decline, by a same-key retry or a lookup), every attempt for the key must go back to it — sending the key to
 * another processor could charge the customer twice, because idempotency keys are only unique *per processor*. The
 * [ProcessorRouter] pins the key on an unknown outcome and unpins it once a decision arrives.
 *
 * Pins must live at least as long as the retry run that uses the key, and be visible to every instance that might
 * retry it. [InMemoryRoutePins] covers a single process; a service with several instances, or whose retries are
 * resumed by a job scheduler in another process, needs a shared store such as `PostgresRoutePins` in the
 * `payments-idempotency-postgres` module.
 */
public interface RoutePins {
    /** The processor [key] is pinned to, or `null` when it may be routed freely. */
    public fun pinnedTo(key: IdempotencyKey): ProcessorId?

    /** Pins [key] to [processorId], replacing any earlier pin. */
    public fun pin(key: IdempotencyKey, processorId: ProcessorId)

    /** Removes the pin for [key], if any. */
    public fun unpin(key: IdempotencyKey)
}

/** [RoutePins] in a concurrent map. For tests and single-process services. */
public class InMemoryRoutePins : RoutePins {
    private val pins = ConcurrentHashMap<IdempotencyKey, ProcessorId>()

    /** Number of keys currently pinned. */
    public val size: Int get() = pins.size

    override fun pinnedTo(key: IdempotencyKey): ProcessorId? = pins[key]

    override fun pin(key: IdempotencyKey, processorId: ProcessorId) {
        pins[key] = processorId
    }

    override fun unpin(key: IdempotencyKey) {
        pins.remove(key)
    }
}
