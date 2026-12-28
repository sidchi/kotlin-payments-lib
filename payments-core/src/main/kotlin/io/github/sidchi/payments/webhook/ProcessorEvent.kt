package io.github.sidchi.payments.webhook

import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.IdempotencyKey
import java.time.Instant

/**
 * A charge event a processor pushed to us, normalized from its wire format.
 *
 * [occurredAt] is informational. Processors don't guarantee delivery order and their clocks are not ours, so nothing
 * here orders events by time: a decision is final, and a [Pending] event never changes state.
 */
public sealed interface ProcessorEvent {
    /** The processor's id for this event; redeliveries repeat it. */
    public val eventId: String

    /** Key of the charge the event is about, as we sent it to the processor. */
    public val idempotencyKey: IdempotencyKey

    /** When the processor says it happened. */
    public val occurredAt: Instant

    /** The charge was approved or declined. */
    public data class Decided(
        override val eventId: String,
        override val occurredAt: Instant,
        /** [ChargeResult.Approved] or [ChargeResult.Declined]. */
        public val result: ChargeResult,
    ) : ProcessorEvent {
        init {
            require(result !is ChargeResult.Failed) { "A decision is an approval or a decline" }
            requireValidEventId(eventId)
        }

        override val idempotencyKey: IdempotencyKey get() = result.idempotencyKey
    }

    /** The processor has the charge but has not decided it yet. */
    public data class Pending(
        override val eventId: String,
        override val occurredAt: Instant,
        override val idempotencyKey: IdempotencyKey,
    ) : ProcessorEvent {
        init {
            requireValidEventId(eventId)
        }
    }

    /** Limits. */
    public companion object {
        /** Longest event id a [WebhookEventStore] must accept. */
        public const val MAX_EVENT_ID_LENGTH: Int = 255
    }
}

private fun requireValidEventId(eventId: String) {
    require(eventId.isNotBlank() && eventId.length <= ProcessorEvent.MAX_EVENT_ID_LENGTH) {
        "Event id must be 1..${ProcessorEvent.MAX_EVENT_ID_LENGTH} characters and not blank"
    }
}

/** Translates one processor's webhook body into a [ProcessorEvent]. The adapter's job, like decline mapping. */
public fun interface WebhookDecoder {
    /** Decodes a body whose signature has already been verified. Must not throw for bad input. */
    public fun decode(body: ByteArray): DecodedWebhook
}

/** Result of [WebhookDecoder.decode]. */
public sealed interface DecodedWebhook {
    /** A charge event we understand. */
    public data class Event(
        /** The normalized event. */
        public val event: ProcessorEvent,
    ) : DecodedWebhook

    /** A well-formed event of a type we don't handle. Acknowledge it, or the processor redelivers it forever. */
    public data class Unsupported(
        /** The processor's event type. */
        public val type: String,
    ) : DecodedWebhook

    /** The body can't be read. */
    public data class Malformed(
        /** What was wrong, for logs. */
        public val detail: String,
    ) : DecodedWebhook
}
