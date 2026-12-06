package io.github.sidchi.payments.accountupdater

import io.github.sidchi.payments.domain.CardBrand
import io.github.sidchi.payments.domain.CardExpiry
import io.github.sidchi.payments.domain.TokenizedCard
import java.time.Instant
import java.time.LocalDate

// Synthetic cards only: tokens, last fours and expiries are made up.

internal fun card(
    token: String,
    expiry: String = "03/27",
    last4: String = "4242",
    brand: CardBrand = CardBrand.VISA,
): TokenizedCard = TokenizedCard(token, brand, last4, CardExpiry.parse(expiry))

internal fun day(text: String): LocalDate = LocalDate.parse(text)

internal fun at(text: String): Instant = Instant.parse(text)

internal val SUBMITTED: Instant = at("2026-12-01T02:00:00Z")

internal fun header(timestamp: Instant = SUBMITTED): BatchHeader =
    BatchHeader(merchantId = "merchant_042", batchId = "batch-2026-12-01", timestamp = timestamp)
