package io.github.sidchi.payments.webhook

import io.github.sidchi.payments.domain.ChargeResult

/** Why a delivery was refused before anything was looked up. */
public enum class WebhookRejection {
    /** No endpoint is configured for the processor. */
    UNKNOWN_PROCESSOR,

    /** The signature header can't be parsed. */
    MALFORMED_HEADER,

    /** The signed timestamp is outside the replay window. */
    OUTSIDE_TOLERANCE,

    /** The signature matches no active secret. */
    BAD_SIGNATURE,

    /** The signature is good but the body can't be decoded. */
    MALFORMED_PAYLOAD,
}

/** How a decision we had on record relates to the one the processor just sent. */
public enum class ConflictKind {
    /** Two different approvals exist for one key: the customer has probably been charged twice. Refund one. */
    DOUBLE_APPROVAL,

    /** We recorded a decline or rejection, but the processor says money moved. */
    APPROVED_AFTER_FAILURE,

    /** The same charge id was reported both approved and declined. */
    CONTRADICTORY_DECISION,

    /**
     * This approval was recorded while another processor still has an unresolved attempt on the key, which may also
     * approve. Look it up there.
     */
    UNRESOLVED_ELSEWHERE,
}

/**
 * What [WebhookHandler.handle] did with a delivery.
 *
 * [acknowledge] tells the HTTP layer what to answer: `true` for 2xx (don't send it again), `false` for a non-2xx so
 * the processor redelivers later.
 */
public sealed interface WebhookOutcome {
    /** Whether to answer the processor with a 2xx. */
    public val acknowledge: Boolean get() = true

    /** Refused; nothing was read or changed. Answer 4xx. */
    public data class Rejected(
        /** Why. */
        public val reason: WebhookRejection,
    ) : WebhookOutcome {
        override val acknowledge: Boolean get() = false
    }

    /** The event was already handled. */
    public data object Duplicate : WebhookOutcome

    /** Nothing to do: a pending charge or an event type we don't handle. */
    public data object Ignored : WebhookOutcome

    /** The key was waiting on this decision, and replays now return it. */
    public data class Resolved(
        /** The event applied. */
        public val event: ProcessorEvent.Decided,
    ) : WebhookOutcome

    /**
     * Consistent with what was already known: the same decision as on record, or a decline from an attempt that has
     * since been superseded.
     */
    public data class AlreadyKnown(
        /** The event. */
        public val event: ProcessorEvent.Decided,
    ) : WebhookOutcome

    /** The store has no record of the key (released, purged, or charged outside it). Investigate approvals. */
    public data class Unmatched(
        /** The event. */
        public val event: ProcessorEvent.Decided,
    ) : WebhookOutcome

    /**
     * A decline that can't close the key yet, because nothing says the key won't still be charged elsewhere. Not
     * acknowledged: by the redelivery the charge call has finished or the key is pinned.
     */
    public data class Deferred(
        /** The event. */
        public val event: ProcessorEvent.Decided,
    ) : WebhookOutcome {
        override val acknowledge: Boolean get() = false
    }

    /** The processor contradicts our records. Stored results are never overwritten; alert a person. */
    public data class Conflict(
        /** The event. */
        public val event: ProcessorEvent.Decided,
        /** What kind of contradiction. */
        public val kind: ConflictKind,
        /** The result on record. */
        public val stored: ChargeResult,
    ) : WebhookOutcome
}
