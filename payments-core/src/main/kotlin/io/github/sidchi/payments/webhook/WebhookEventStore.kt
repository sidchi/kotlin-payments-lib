package io.github.sidchi.payments.webhook

import io.github.sidchi.payments.gateway.ProcessorId
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Remembers which processor events have been fully handled, so redeliveries are acknowledged without work.
 *
 * An event is recorded **after** its effects are applied, never claimed beforehand: a crash in between leaves it
 * unrecorded and the redelivery applies it again, which is safe because applying is idempotent. Claiming first would
 * turn that crash into a silently lost event.
 */
public interface WebhookEventStore {
    /** True when [markProcessed] was called for this event and it has not been purged. */
    public fun isProcessed(processorId: ProcessorId, eventId: String): Boolean

    /** Records the event as handled at [at]. Recording it again is a no-op that keeps the first time. */
    public fun markProcessed(processorId: ProcessorId, eventId: String, at: Instant)

    /**
     * Deletes records processed before [cutoff] and returns how many. Retention should exceed the processor's longest
     * redelivery schedule, often several days.
     */
    public fun purgeProcessedBefore(cutoff: Instant): Int
}

/** [WebhookEventStore] in a concurrent map. For tests and single-process services. */
public class InMemoryWebhookEventStore : WebhookEventStore {
    private val processed = ConcurrentHashMap<Pair<ProcessorId, String>, Instant>()

    override fun isProcessed(processorId: ProcessorId, eventId: String): Boolean =
        processed.containsKey(processorId to eventId)

    override fun markProcessed(processorId: ProcessorId, eventId: String, at: Instant) {
        processed.putIfAbsent(processorId to eventId, at)
    }

    override fun purgeProcessedBefore(cutoff: Instant): Int {
        var purged = 0
        processed.entries.removeIf { entry -> entry.value.isBefore(cutoff).also { if (it) purged++ } }
        return purged
    }
}
