package io.github.sidchi.payments.examples

import io.github.sidchi.payments.domain.Conversion
import io.github.sidchi.payments.domain.Currency
import io.github.sidchi.payments.domain.Money
import io.github.sidchi.payments.fx.CurrencyConverter
import io.github.sidchi.payments.fx.InMemoryExchangeRateProvider
import io.github.sidchi.payments.fx.RateSnapshot
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/**
 * Converting a presentment amount into other currencies with an explicit rounding mode and a rate snapshot that
 * says where it came from and when. The rates are synthetic samples, not market data.
 */
public class MultiCurrencyExample {
    private val publishedAt: Instant = Instant.parse("2026-12-01T00:00:00Z")

    private val snapshot = RateSnapshot(
        base = Currency.EUR,
        rates = mapOf(
            Currency.USD to BigDecimal("1.0842"),
            Currency.JPY to BigDecimal("162.35"),
        ),
        asOf = publishedAt,
        source = "sample",
    )

    private val maxRateAge = Duration.ofHours(26)

    private val converter = CurrencyConverter(
        provider = InMemoryExchangeRateProvider(snapshot),
        maxRateAge = maxRateAge,
        clock = Clock.fixed(publishedAt.plus(Duration.ofHours(1)), ZoneOffset.UTC),
    )

    /** EUR 19.99 in USD (two minor units), rounded half-even. */
    public fun euroToDollars(): Conversion =
        converter.convert(Money.of("19.99", Currency.EUR), Currency.USD, RoundingMode.HALF_EVEN)

    /** EUR 19.99 in JPY, which has no minor unit, so the result is whole yen. */
    public fun euroToYen(): Conversion =
        converter.convert(Money.of("19.99", Currency.EUR), Currency.JPY, RoundingMode.HALF_EVEN)
}
