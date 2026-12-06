package io.github.sidchi.payments.accountupdater

import io.github.sidchi.payments.domain.CardBrand
import io.github.sidchi.payments.domain.CardExpiry
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain

class AccountUpdateSpec : FunSpec({
    val onFile = card("tok_synthetic_a1", expiry = "03/27")

    test("a new account replaces the card on file, brand included") {
        val replacement = card("tok_synthetic_b7", expiry = "09/30", last4 = "8812", brand = CardBrand.MASTERCARD)

        AccountUpdate.NewAccount(replacement).applyTo(onFile) shouldBe
            CardOnFileDecision.KeepCharging(replacement, changed = true)
    }

    test("a later expiry renews the card on file and keeps its token") {
        AccountUpdate.NewExpiry(CardExpiry.parse("03/30")).applyTo(onFile) shouldBe
            CardOnFileDecision.KeepCharging(onFile.copy(expiry = CardExpiry.parse("03/30")), changed = true)
    }

    test("an expiry that isn't later than the one on file is ignored") {
        AccountUpdate.NewExpiry(CardExpiry.parse("03/27")).applyTo(onFile) shouldBe
            CardOnFileDecision.KeepCharging(onFile, changed = false)
        AccountUpdate.NewExpiry(CardExpiry.parse("11/26")).applyTo(onFile) shouldBe
            CardOnFileDecision.KeepCharging(onFile, changed = false)
    }

    test("closed accounts and opted-out cardholders need a new payment method") {
        AccountUpdate.AccountClosed.applyTo(onFile) shouldBe
            CardOnFileDecision.RequestNewPaymentMethod(AccountUpdate.AccountClosed)
        AccountUpdate.ContactCardholder.applyTo(onFile) shouldBe
            CardOnFileDecision.RequestNewPaymentMethod(AccountUpdate.ContactCardholder)
    }

    test("no change and no match keep the card on file") {
        AccountUpdate.NoChange.applyTo(onFile) shouldBe CardOnFileDecision.KeepCharging(onFile, changed = false)
        AccountUpdate.NoMatch.applyTo(onFile) shouldBe CardOnFileDecision.KeepCharging(onFile, changed = false)
    }

    test("an update about a card that was already replaced is ignored, even a closure") {
        // tok_a1 was replaced by tok_b7 in real time; the batch then reports that tok_a1 closed.
        val replaced = card("tok_synthetic_b7", expiry = "09/30")

        AccountUpdate.AccountClosed.applyTo(replaced, inquiredToken = onFile.token) shouldBe
            CardOnFileDecision.KeepCharging(replaced, changed = false)
        AccountUpdate.NewExpiry(CardExpiry.parse("03/31")).applyTo(replaced, inquiredToken = onFile.token) shouldBe
            CardOnFileDecision.KeepCharging(replaced, changed = false)
    }

    test("a replacement identical to the card on file is not a change") {
        AccountUpdate.NewAccount(onFile).applyTo(onFile) shouldBe
            CardOnFileDecision.KeepCharging(onFile, changed = false)
    }

    test("every update has its own response code") {
        val all = listOf(
            AccountUpdate.NewAccount(onFile),
            AccountUpdate.NewExpiry(onFile.expiry),
            AccountUpdate.AccountClosed,
            AccountUpdate.ContactCardholder,
            AccountUpdate.NoChange,
            AccountUpdate.NoMatch,
        )
        all.map { it.code } shouldContainExactlyInAnyOrder listOf('A', 'E', 'C', 'Q', 'V', 'N')
        AccountUpdate::class.sealedSubclasses.size shouldBe all.size
    }

    test("response records redact the inquired token") {
        val record = ResponseRecord("sub_1001", "tok_synthetic_secret_a1", AccountUpdate.NoChange)

        record.toString() shouldNotContain "secret"
    }
})
