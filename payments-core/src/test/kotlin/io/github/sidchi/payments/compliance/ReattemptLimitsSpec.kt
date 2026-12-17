package io.github.sidchi.payments.compliance

import io.github.sidchi.payments.domain.CardBrand
import io.github.sidchi.payments.domain.CardExpiry
import io.github.sidchi.payments.domain.TokenizedCard
import io.github.sidchi.payments.domain.Wallet
import io.github.sidchi.payments.domain.WalletProvider
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldNotContain
import java.time.Duration

class ReattemptLimitsSpec : FunSpec({
    val visaLimit = listOf(AttemptLimit(3, Duration.ofDays(1)))
    val fallback = listOf(AttemptLimit(5, Duration.ofDays(7)))
    val limits = ReattemptLimits(mapOf(CardBrand.VISA to visaLimit), fallback)

    fun card(brand: CardBrand, token: String = "tok_synthetic_1", year: Int = 2028) =
        TokenizedCard(token, brand, "4242", CardExpiry(month = 12, year = year))

    test("a card gets its brand's limits") {
        limits.limitsFor(card(CardBrand.VISA)) shouldBe visaLimit
    }

    test("a brand without its own limits gets the fallback") {
        limits.limitsFor(card(CardBrand.AMEX)) shouldBe fallback
    }

    test("a wallet is limited by its funding card's brand, when disclosed") {
        val wallet = Wallet(WalletProvider.APPLE_PAY, "tok_synthetic_wallet", cardBrand = CardBrand.VISA)
        limits.limitsFor(wallet) shouldBe visaLimit
        limits.limitsFor(wallet.copy(cardBrand = null)) shouldBe fallback
    }

    test("limits that could never admit anything are rejected") {
        shouldThrow<IllegalArgumentException> { AttemptLimit(0, Duration.ofDays(1)) }
        shouldThrow<IllegalArgumentException> { AttemptLimit(1, Duration.ZERO) }
    }

    test("an empty list of limits is rejected rather than meaning unlimited") {
        shouldThrow<IllegalArgumentException> { ReattemptLimits(emptyMap(), emptyList()) }
        shouldThrow<IllegalArgumentException> { ReattemptLimits(mapOf(CardBrand.VISA to emptyList()), fallback) }
    }

    test("a credential id is a digest of the token and never contains it") {
        val id = CredentialId.of(card(CardBrand.VISA, token = "tok_synthetic_secret"))
        id.value shouldMatch Regex("[0-9a-f]{64}")
        id.value shouldNotContain "tok_synthetic_secret"
    }

    test("an expiry refresh keeps the credential id; a replacement token changes it") {
        val original = CredentialId.of(card(CardBrand.VISA, year = 2027))
        CredentialId.of(card(CardBrand.VISA, year = 2031)) shouldBe original
        CredentialId.of(card(CardBrand.VISA, token = "tok_synthetic_2")) shouldNotBe original
    }
})
