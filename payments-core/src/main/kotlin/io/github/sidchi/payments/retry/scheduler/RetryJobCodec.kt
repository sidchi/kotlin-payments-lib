package io.github.sidchi.payments.retry.scheduler

import io.github.sidchi.payments.domain.CardBrand
import io.github.sidchi.payments.domain.CardExpiry
import io.github.sidchi.payments.domain.ChargeInitiator
import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.Currency
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.domain.Money
import io.github.sidchi.payments.domain.PaymentMethod
import io.github.sidchi.payments.domain.TokenizedCard
import io.github.sidchi.payments.domain.Wallet
import io.github.sidchi.payments.domain.WalletProvider
import io.github.sidchi.payments.idempotency.ChargeResultCodec
import io.github.sidchi.payments.retry.Attempt
import io.github.sidchi.payments.retry.AttemptSource
import io.github.sidchi.payments.retry.RetryHistory
import io.github.sidchi.payments.retry.StopReason
import java.time.Instant

/**
 * Flattens the two things a [RetryJob] persists, the [ChargeRequest] and the [RetryHistory], into `Map<String, String>`
 * and back.
 *
 * Like [ChargeResultCodec], whose encoding it embeds for every attempt's result, the maps are flat so a store can keep
 * them as one `jsonb` object that operators can query (`history->>'attempts'`, `request->>'amount.currency'`) without
 * a JSON library in the core module. Keys are dotted paths; attempt `n` lives under `a<n>.`. Every map carries a
 * version so the encoding can evolve; decoding an unknown version fails loudly rather than guessing.
 *
 * Only tokens are ever stored; [io.github.sidchi.payments.domain.PaymentMethod] cannot hold a raw card number.
 */
public object RetryJobCodec {
    /** Version written to, and required of, every encoded map. */
    public const val VERSION: String = "1"

    /** Encodes [request]. */
    public fun encodeRequest(request: ChargeRequest): Map<String, String> = buildMap {
        put(F_VERSION, VERSION)
        put(F_KEY, request.idempotencyKey.value)
        put(F_AMOUNT_MINOR, request.amount.amountMinor.toString())
        put(F_AMOUNT_CURRENCY, request.amount.currency.code)
        put(F_SETTLEMENT, request.settlementCurrency.code)
        put(F_CUSTOMER, request.customerId)
        put(F_INITIATOR, request.initiator.name)
        request.description?.let { put(F_DESCRIPTION, it) }
        request.metadata.forEach { (name, value) -> put(META_PREFIX + name, value) }
        putPaymentMethod(request.paymentMethod)
    }

    /** Decodes a map written by [encodeRequest]. */
    public fun decodeRequest(fields: Map<String, String>): ChargeRequest {
        requireVersion(fields)
        val amount = Money.ofMinor(
            fields.required(F_AMOUNT_MINOR).let {
                requireNotNull(it.toLongOrNull()) { "Field '$F_AMOUNT_MINOR' is not a whole number: '$it'" }
            },
            Currency.of(fields.required(F_AMOUNT_CURRENCY)),
        )
        return ChargeRequest(
            idempotencyKey = IdempotencyKey(fields.required(F_KEY)),
            amount = amount,
            paymentMethod = fields.paymentMethod(),
            customerId = fields.required(F_CUSTOMER),
            initiator = enumValueOf<ChargeInitiator>(fields.required(F_INITIATOR)),
            description = fields[F_DESCRIPTION],
            metadata = fields.filterKeys { it.startsWith(META_PREFIX) }.mapKeys { it.key.removePrefix(META_PREFIX) },
            settlementCurrency = Currency.of(fields.required(F_SETTLEMENT)),
        )
    }

    /** Encodes [history], including every attempt's result. */
    public fun encodeHistory(history: RetryHistory): Map<String, String> = buildMap {
        put(F_VERSION, VERSION)
        put(F_KEY, history.baseKey.value)
        put(F_ATTEMPTS, history.attempts.size.toString())
        history.nextAttemptAt?.let { put(F_NEXT_AT, it.toString()) }
        history.stopReason?.let { put(F_STOP_REASON, it.name) }
        history.attempts.forEach { attempt ->
            val prefix = "a${attempt.number}."
            put(prefix + F_STARTED_AT, attempt.startedAt.toString())
            put(prefix + F_SOURCE, attempt.source.name)
            ChargeResultCodec.encode(attempt.result).forEach { (name, value) -> put(prefix + RESULT + name, value) }
        }
    }

    /** Decodes a map written by [encodeHistory]. */
    public fun decodeHistory(fields: Map<String, String>): RetryHistory {
        requireVersion(fields)
        val count = fields.required(F_ATTEMPTS).let {
            requireNotNull(it.toIntOrNull()) { "Field '$F_ATTEMPTS' is not a whole number: '$it'" }
        }
        val attempts = (1..count).map { number ->
            val prefix = "a$number."
            val result = ChargeResultCodec.decode(
                fields.filterKeys { it.startsWith(prefix + RESULT) }.mapKeys { it.key.removePrefix(prefix + RESULT) },
            )
            Attempt(
                number = number,
                idempotencyKey = result.idempotencyKey,
                startedAt = Instant.parse(fields.required(prefix + F_STARTED_AT)),
                result = result,
                source = enumValueOf<AttemptSource>(fields.required(prefix + F_SOURCE)),
            )
        }
        return RetryHistory(
            baseKey = IdempotencyKey(fields.required(F_KEY)),
            attempts = attempts,
            nextAttemptAt = fields[F_NEXT_AT]?.let(Instant::parse),
            stopReason = fields[F_STOP_REASON]?.let { enumValueOf<StopReason>(it) },
        )
    }

    private fun MutableMap<String, String>.putPaymentMethod(method: PaymentMethod) {
        put(F_PM_TOKEN, method.token)
        when (method) {
            is TokenizedCard -> {
                put(F_PM_TYPE, PM_CARD)
                put(F_PM_BRAND, method.brand.name)
                put(F_PM_LAST4, method.last4)
                put(F_PM_EXP_MONTH, method.expiry.month.toString())
                put(F_PM_EXP_YEAR, method.expiry.year.toString())
            }
            is Wallet -> {
                put(F_PM_TYPE, PM_WALLET)
                put(F_PM_PROVIDER, method.provider.name)
                method.cardBrand?.let { put(F_PM_BRAND, it.name) }
                method.last4?.let { put(F_PM_LAST4, it) }
            }
        }
    }

    private fun Map<String, String>.paymentMethod(): PaymentMethod = when (val type = required(F_PM_TYPE)) {
        PM_CARD -> TokenizedCard(
            token = required(F_PM_TOKEN),
            brand = enumValueOf<CardBrand>(required(F_PM_BRAND)),
            last4 = required(F_PM_LAST4),
            expiry = CardExpiry(month = required(F_PM_EXP_MONTH).toInt(), year = required(F_PM_EXP_YEAR).toInt()),
        )
        PM_WALLET -> Wallet(
            provider = enumValueOf<WalletProvider>(required(F_PM_PROVIDER)),
            token = required(F_PM_TOKEN),
            cardBrand = this[F_PM_BRAND]?.let { enumValueOf<CardBrand>(it) },
            last4 = this[F_PM_LAST4],
        )
        else -> throw IllegalArgumentException("Unknown payment method type '$type'")
    }

    private fun requireVersion(fields: Map<String, String>) {
        val version = fields.required(F_VERSION)
        require(version == VERSION) { "Unsupported retry job encoding version '$version'" }
    }

    private fun Map<String, String>.required(field: String): String =
        requireNotNull(this[field]) { "Missing field '$field'" }

    private const val F_VERSION = "v"
    private const val F_KEY = "idempotencyKey"
    private const val F_AMOUNT_MINOR = "amount.minor"
    private const val F_AMOUNT_CURRENCY = "amount.currency"
    private const val F_SETTLEMENT = "settlementCurrency"
    private const val F_CUSTOMER = "customerId"
    private const val F_INITIATOR = "initiator"
    private const val F_DESCRIPTION = "description"
    private const val META_PREFIX = "meta."
    private const val F_PM_TYPE = "pm.type"
    private const val F_PM_TOKEN = "pm.token"
    private const val F_PM_BRAND = "pm.brand"
    private const val F_PM_LAST4 = "pm.last4"
    private const val F_PM_EXP_MONTH = "pm.expMonth"
    private const val F_PM_EXP_YEAR = "pm.expYear"
    private const val F_PM_PROVIDER = "pm.provider"
    private const val PM_CARD = "CARD"
    private const val PM_WALLET = "WALLET"
    private const val F_ATTEMPTS = "attempts"
    private const val F_NEXT_AT = "nextAttemptAt"
    private const val F_STOP_REASON = "stopReason"
    private const val F_STARTED_AT = "startedAt"
    private const val F_SOURCE = "source"
    private const val RESULT = "r."
}
