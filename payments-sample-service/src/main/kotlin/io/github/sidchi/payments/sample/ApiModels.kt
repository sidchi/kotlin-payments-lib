package io.github.sidchi.payments.sample

import io.github.sidchi.payments.domain.CardBrand
import io.github.sidchi.payments.domain.CardExpiry
import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.Currency
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.domain.Money
import io.github.sidchi.payments.domain.TokenizedCard
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.Serializable

/** Body of `POST /v1/charges`. */
@Serializable
internal data class ChargeBody(
    val amountMinor: Long,
    val currency: String,
    val customerId: String,
    val card: CardBody,
) {
    /**
     * Maps the wire format to the domain. A rejection names the field and never echoes its value, so a client that
     * mistakenly sends a card number doesn't get it reflected into responses and logs.
     */
    fun toChargeRequest(key: IdempotencyKey): ChargeRequest {
        val paymentMethod = card.toPaymentMethod()
        val amount = field("currency") { Money.ofMinor(amountMinor, Currency.of(currency)) }
        return field("amountMinor or customerId") {
            ChargeRequest(
                idempotencyKey = key,
                amount = amount,
                paymentMethod = paymentMethod,
                customerId = customerId,
            )
        }
    }
}

/** A tokenized card. There is deliberately no field for a card number. */
@Serializable
internal data class CardBody(
    val token: String,
    val brand: String,
    val last4: String,
    /** `MM/YY`. */
    val expiry: String,
) {
    fun toPaymentMethod(): TokenizedCard {
        val cardBrand = field("card.brand") { CardBrand.valueOf(brand.uppercase()) }
        val cardExpiry = field("card.expiry") { CardExpiry.parse(expiry) }
        return field("card.token or card.last4") { TokenizedCard(token, cardBrand, last4, cardExpiry) }
    }
}

/** Answer to `POST /v1/charges`. */
@Serializable
internal data class ChargeReply(
    /** `approved`, `declined`, `unknown`, `unavailable`, `invalid`, `in_progress` or `key_reused`. */
    val status: String,
    val chargeId: String? = null,
    val declineReason: String? = null,
)

/** Answer to a request that couldn't be read. */
@Serializable
internal data class ErrorReply(val error: String)

/** Runs [parse], turning a domain validation failure into a 400 that names [name]. */
internal fun <T> field(name: String, parse: () -> T): T = try {
    parse()
} catch (e: IllegalArgumentException) {
    throw BadRequestException("Invalid $name", e)
}
