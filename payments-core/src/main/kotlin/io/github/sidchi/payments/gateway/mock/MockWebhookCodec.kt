package io.github.sidchi.payments.gateway.mock

import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.Currency
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.domain.Money
import io.github.sidchi.payments.webhook.DecodedWebhook
import io.github.sidchi.payments.webhook.ProcessorEvent
import io.github.sidchi.payments.webhook.WebhookDecoder
import java.net.URLDecoder
import java.net.URLEncoder
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * The webhook wire format of the mock processors: a form-encoded body (`type=charge.declined&event_id=...`), chosen so
 * the core module needs no JSON library. Raw decline codes go through the [dialect], as for synchronous responses.
 * A real adapter would parse its processor's documented payload here.
 */
public class MockWebhookCodec(
    private val dialect: ProcessorDialect,
) : WebhookDecoder {
    /**
     * The body a mock processor would send for [event]. Declines carry their raw code, and FX conversions are not
     * sent: an approval decoded from a webhook has no settlement conversion.
     */
    public fun encode(event: ProcessorEvent): ByteArray {
        val fields = linkedMapOf(
            "event_id" to event.eventId,
            "occurred_at" to event.occurredAt.toString(),
            "idempotency_key" to event.idempotencyKey.value,
        )
        when (event) {
            is ProcessorEvent.Pending -> fields["type"] = PENDING
            is ProcessorEvent.Decided -> when (val result = event.result) {
                is ChargeResult.Approved -> {
                    fields["type"] = APPROVED
                    fields["charge_id"] = result.chargeId
                    fields["amount_minor"] = result.amount.amountMinor.toString()
                    fields["currency"] = result.amount.currency.code
                    result.authorizationCode?.let { fields["authorization_code"] = it }
                }
                is ChargeResult.Declined -> {
                    fields["type"] = DECLINED
                    result.chargeId?.let { fields["charge_id"] = it }
                    fields["decline_code"] = requireNotNull(result.decline.rawCode) { "Decline has no raw code" }
                }
                is ChargeResult.Failed -> error("A decision is never a failure")
            }
        }
        return fields.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, UTF_8)}" }.toByteArray()
    }

    override fun decode(body: ByteArray): DecodedWebhook = try {
        val fields = body.decodeToString().split('&').associate { pair ->
            val (name, value) = pair.split('=', limit = 2).also { require(it.size == 2) { "Field without a value" } }
            name to URLDecoder.decode(value, UTF_8)
        }
        read(fields)
    } catch (e: IllegalArgumentException) {
        malformed(e)
    } catch (e: DateTimeParseException) {
        malformed(e)
    }

    private fun malformed(cause: RuntimeException) = DecodedWebhook.Malformed(cause.message ?: "Unreadable body")

    private fun read(fields: Map<String, String>): DecodedWebhook {
        fun field(name: String) = requireNotNull(fields[name]) { "Missing field '$name'" }
        val type = field("type")
        if (type !in setOf(APPROVED, DECLINED, PENDING)) return DecodedWebhook.Unsupported(type)

        val eventId = field("event_id")
        val occurredAt = Instant.parse(field("occurred_at"))
        val key = IdempotencyKey(field("idempotency_key"))
        val event = when (type) {
            APPROVED -> {
                val amount = Money(field("amount_minor").toLong(), Currency.of(field("currency")))
                ProcessorEvent.Decided(
                    eventId,
                    occurredAt,
                    ChargeResult.Approved(key, field("charge_id"), amount, fields["authorization_code"]),
                )
            }
            DECLINED -> ProcessorEvent.Decided(
                eventId,
                occurredAt,
                ChargeResult.Declined(key, dialect.toDecline(field("decline_code")), fields["charge_id"]),
            )
            else -> ProcessorEvent.Pending(eventId, occurredAt, key)
        }
        return DecodedWebhook.Event(event)
    }

    private companion object {
        const val APPROVED = "charge.approved"
        const val DECLINED = "charge.declined"
        const val PENDING = "charge.pending"
        const val UTF_8 = "UTF-8"
    }
}
