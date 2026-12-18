package io.github.sidchi.payments.compliance

import io.github.sidchi.payments.domain.CardBrand
import io.github.sidchi.payments.domain.PaymentMethod
import io.github.sidchi.payments.domain.TokenizedCard
import io.github.sidchi.payments.domain.Wallet
import java.time.Duration

/** At most [maxAttempts] counted attempts on one credential in any rolling [window]. */
public data class AttemptLimit(
    /** Most counted attempts allowed inside [window], the first attempt included. */
    public val maxAttempts: Int,
    /** Length of the rolling window. An attempt stops counting once it is this old. */
    public val window: Duration,
) {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be at least 1, was $maxAttempts" }
        require(!window.isNegative && !window.isZero) { "window must be positive, was $window" }
    }
}

/**
 * The [AttemptLimit]s that apply to each card network. Every limit in a list must hold at once, so a network can have
 * both a short burst limit and a long one.
 */
public class ReattemptLimits(
    byBrand: Map<CardBrand, List<AttemptLimit>>,
    fallback: List<AttemptLimit>,
) {
    private val byBrand: Map<CardBrand, List<AttemptLimit>> = byBrand.mapValues { it.value.toList() }
    private val fallback: List<AttemptLimit> = fallback.toList()

    init {
        require(this.fallback.isNotEmpty()) { "fallback needs at least one limit" }
        val empty = this.byBrand.filterValues { it.isEmpty() }.keys
        require(empty.isEmpty()) { "Brands configured with no limits: $empty" }
    }

    /**
     * Limits for [paymentMethod]: its card brand's, or the fallback when the brand has none or isn't known (a wallet
     * that doesn't disclose its funding card).
     */
    public fun limitsFor(paymentMethod: PaymentMethod): List<AttemptLimit> {
        val brand = when (paymentMethod) {
            is TokenizedCard -> paymentMethod.brand
            is Wallet -> paymentMethod.cardBrand
        }
        return brand?.let { byBrand[it] } ?: fallback
    }

    /** Presets. */
    public companion object {
        private val THIRTY_DAYS: Duration = Duration.ofDays(30)

        /**
         * Illustrative limits shaped like the publicly discussed Visa and Mastercard excessive-reattempt programs.
         * They are a starting point for tests and demos, **not** a statement of current network rules: take the real
         * numbers from your acquirer.
         */
        public val SAMPLE: ReattemptLimits = ReattemptLimits(
            byBrand = mapOf(
                CardBrand.VISA to listOf(AttemptLimit(maxAttempts = 15, window = THIRTY_DAYS)),
                CardBrand.MASTERCARD to listOf(
                    AttemptLimit(maxAttempts = 10, window = Duration.ofHours(24)),
                    AttemptLimit(maxAttempts = 35, window = THIRTY_DAYS),
                ),
            ),
            fallback = listOf(AttemptLimit(maxAttempts = 15, window = THIRTY_DAYS)),
        )
    }
}
