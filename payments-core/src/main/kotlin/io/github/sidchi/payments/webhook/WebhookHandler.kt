package io.github.sidchi.payments.webhook

import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.idempotency.IdempotencyRecord
import io.github.sidchi.payments.idempotency.Resolution
import io.github.sidchi.payments.idempotency.ResolvableIdempotencyStore
import io.github.sidchi.payments.routing.RoutePins
import java.time.Clock

/** How to authenticate and read one processor's webhooks. Secrets are per processor. */
public data class WebhookEndpoint(
    /** Checks the signature. */
    public val verifier: WebhookVerifier,
    /** Reads the body. */
    public val decoder: WebhookDecoder,
)

/**
 * Turns processor webhooks into resolved idempotency keys: verify, decode, deduplicate, apply.
 *
 * ### When a webhook may close a key
 *
 * An **approval** always may: money moved, so every later attempt on the key must replay it.
 *
 * A **decline** only speaks for one processor. With a [io.github.sidchi.payments.routing.ProcessorRouter] the same
 * key may be in flight at the next processor, and recording the first one's decline would make replays report
 * "declined" for a charge that then succeeds. So with [pins] a decline closes the key only when the key is pinned to
 * the sender (its outcome there was unknown, and the router won't go elsewhere until it is known). Pinned elsewhere,
 * it is old news; not pinned at all, it is [WebhookOutcome.Deferred] for redelivery. Pass `pins = null` only when
 * each key is ever sent to a single processor.
 *
 * ### Ordering and redelivery
 *
 * Deliveries may be late, repeated, concurrent or out of order. Applying is idempotent (the store is first-writer-wins
 * and never overwrites), so no ordering is assumed and no lock is taken around it. Exceptions from the stores
 * propagate; answer 5xx and let the processor redeliver.
 *
 * A route pin is removed only for a decline, or for an approval that is on record. Removing it for an approval we
 * could not record would let a retry of the key reach a second processor.
 */
public class WebhookHandler(
    private val endpoints: Map<ProcessorId, WebhookEndpoint>,
    private val store: ResolvableIdempotencyStore,
    /** The router's pins, or `null` when no router can move a key between processors. */
    private val pins: RoutePins?,
    private val events: WebhookEventStore,
    private val clock: Clock = Clock.systemUTC(),
) {
    /**
     * Handles one delivery from [processorId] (taken from the endpoint URL, never from the body).
     *
     * @param signatureHeader the signature header's value, or `null` if the request had none.
     * @param body the raw request bytes, exactly as received.
     */
    public fun handle(processorId: ProcessorId, signatureHeader: String?, body: ByteArray): WebhookOutcome {
        val endpoint = endpoints[processorId]
            ?: return WebhookOutcome.Rejected(WebhookRejection.UNKNOWN_PROCESSOR)
        return when (val checked = endpoint.verifier.verify(signatureHeader.orEmpty(), body)) {
            is SignatureVerification.Refused -> WebhookOutcome.Rejected(checked.reason.toRejection())
            is SignatureVerification.Verified -> when (val decoded = endpoint.decoder.decode(body)) {
                is DecodedWebhook.Malformed -> WebhookOutcome.Rejected(WebhookRejection.MALFORMED_PAYLOAD)
                is DecodedWebhook.Unsupported -> WebhookOutcome.Ignored
                is DecodedWebhook.Event -> deduplicated(processorId, decoded.event)
            }
        }
    }

    private fun deduplicated(processorId: ProcessorId, event: ProcessorEvent): WebhookOutcome {
        if (events.isProcessed(processorId, event.eventId)) return WebhookOutcome.Duplicate
        val outcome = when (event) {
            is ProcessorEvent.Pending -> WebhookOutcome.Ignored
            is ProcessorEvent.Decided -> apply(processorId, event)
        }
        // A deferred event must be applied on redelivery, so it is not recorded.
        if (outcome.acknowledge) events.markProcessed(processorId, event.eventId, clock.instant())
        return outcome
    }

    private fun apply(processorId: ProcessorId, event: ProcessorEvent.Decided): WebhookOutcome {
        val key = event.idempotencyKey
        return when (val record = store.find(key)) {
            null -> unmatched(processorId, event)
            is IdempotencyRecord.Completed -> compare(processorId, event, record.result)
            is IdempotencyRecord.InProgress -> resolveOpenKey(processorId, event)
        }
    }

    private fun resolveOpenKey(processorId: ProcessorId, event: ProcessorEvent.Decided): WebhookOutcome {
        val pinned = pins?.pinnedTo(event.idempotencyKey)
        val approval = event.result is ChargeResult.Approved
        return when {
            approval || pins == null || pinned == processorId -> complete(processorId, event)
            pinned == null -> WebhookOutcome.Deferred(event)
            else -> WebhookOutcome.AlreadyKnown(event)
        }
    }

    private fun complete(processorId: ProcessorId, event: ProcessorEvent.Decided): WebhookOutcome {
        val key = event.idempotencyKey
        return when (val resolution = store.resolve(key, event.result)) {
            is Resolution.UnknownKey -> unmatched(processorId, event)
            is Resolution.AlreadyCompleted -> compare(processorId, event, resolution.stored)
            is Resolution.Resolved -> {
                val pinned = pins?.pinnedTo(key)
                unpinIfSender(processorId, event)
                if (pinned != null && pinned != processorId) {
                    WebhookOutcome.Conflict(event, ConflictKind.UNRESOLVED_ELSEWHERE, event.result)
                } else {
                    WebhookOutcome.Resolved(event)
                }
            }
        }
    }

    private fun unmatched(processorId: ProcessorId, event: ProcessorEvent.Decided): WebhookOutcome {
        if (event.result is ChargeResult.Declined) unpinIfSender(processorId, event)
        return WebhookOutcome.Unmatched(event)
    }

    private fun compare(
        processorId: ProcessorId,
        event: ProcessorEvent.Decided,
        stored: ChargeResult,
    ): WebhookOutcome {
        val kind = conflictBetween(stored, event.result)
        // Also finishes the job if an earlier delivery resolved the key and died before unpinning.
        if (kind == null) unpinIfSender(processorId, event)
        return if (kind == null) {
            WebhookOutcome.AlreadyKnown(event)
        } else {
            WebhookOutcome.Conflict(event, kind, stored)
        }
    }

    private fun unpinIfSender(processorId: ProcessorId, event: ProcessorEvent.Decided) {
        val key = event.idempotencyKey
        // Check-then-unpin is safe: a pinned key is only ever sent to its pinned processor, so the pin can't move.
        if (pins != null && pins.pinnedTo(key) == processorId) pins.unpin(key)
    }
}

private fun conflictBetween(stored: ChargeResult, reported: ChargeResult): ConflictKind? {
    val storedId = stored.chargeId()
    val sameCharge = storedId != null && storedId == reported.chargeId()
    val bothApproved = stored is ChargeResult.Approved && reported is ChargeResult.Approved
    val agree = (stored is ChargeResult.Approved) == (reported is ChargeResult.Approved)
    return when {
        sameCharge && !agree -> ConflictKind.CONTRADICTORY_DECISION
        bothApproved && !sameCharge -> ConflictKind.DOUBLE_APPROVAL
        reported is ChargeResult.Approved && !agree -> ConflictKind.APPROVED_AFTER_FAILURE
        // Same approval, or a decline that changes nothing (another attempt's, under a cascade).
        else -> null
    }
}

private fun ChargeResult.chargeId(): String? = when (this) {
    is ChargeResult.Approved -> chargeId
    is ChargeResult.Declined -> chargeId
    is ChargeResult.Failed -> null
}

private fun SignatureRejection.toRejection(): WebhookRejection = when (this) {
    SignatureRejection.MALFORMED_HEADER -> WebhookRejection.MALFORMED_HEADER
    SignatureRejection.OUTSIDE_TOLERANCE -> WebhookRejection.OUTSIDE_TOLERANCE
    SignatureRejection.NO_MATCHING_SIGNATURE -> WebhookRejection.BAD_SIGNATURE
}
