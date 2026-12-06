package io.github.sidchi.payments.accountupdater

import io.github.sidchi.payments.domain.CardBrand
import io.github.sidchi.payments.domain.CardExpiry
import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.Duration

class SimulatedCardNetworkSpec : FunSpec({
    val asOf = day("2026-12-03")
    val visa = card("tok_synthetic_a1", expiry = "03/27")

    test("a participating card with no events has no change") {
        SimulatedCardNetwork().inquire(visa, asOf) shouldBe AccountUpdate.NoChange
    }

    test("cards from non-participating brands get no match") {
        val network = SimulatedCardNetwork(participatingBrands = setOf(CardBrand.VISA))
        val amex = card("tok_synthetic_x1", brand = CardBrand.AMEX)
        network.close(amex, day("2026-12-01"))

        network.inquire(amex, asOf) shouldBe AccountUpdate.NoMatch
        SimulatedCardNetwork().inquire(card("tok_synthetic_o1", brand = CardBrand.OTHER), asOf) shouldBe
            AccountUpdate.NoMatch
    }

    test("renewals report the new expiry once effective") {
        val network = SimulatedCardNetwork()
        network.renew(visa, CardExpiry.parse("03/30"), effectiveOn = day("2026-12-02"))

        network.inquire(visa, day("2026-12-01")) shouldBe AccountUpdate.NoChange
        network.inquire(visa, day("2026-12-02")) shouldBe AccountUpdate.NewExpiry(CardExpiry.parse("03/30"))
    }

    test("a renewal to an expiry the merchant already has is no change") {
        val network = SimulatedCardNetwork()
        network.renew(visa, CardExpiry.parse("03/30"), effectiveOn = day("2026-12-02"))

        network.inquire(visa.copy(expiry = CardExpiry.parse("03/30")), asOf) shouldBe AccountUpdate.NoChange
    }

    test("reissues report the replacement card") {
        val network = SimulatedCardNetwork()
        val replacement = card("tok_synthetic_b7", expiry = "09/30", last4 = "8812")
        network.reissue(visa, replacement, effectiveOn = day("2026-12-02"))

        network.inquire(visa, asOf) shouldBe AccountUpdate.NewAccount(replacement)
    }

    test("inquiries follow a chain of reissues and renewals to the newest card") {
        val network = SimulatedCardNetwork()
        val second = card("tok_synthetic_b7", expiry = "09/28", last4 = "8812")
        val third = card("tok_synthetic_c9", expiry = "01/29", last4 = "3005", brand = CardBrand.MASTERCARD)
        network.reissue(visa, second, effectiveOn = day("2026-06-01"))
        network.close(visa, effectiveOn = day("2026-06-15")) // the old number closing after its replacement is routine
        network.renew(second, CardExpiry.parse("09/31"), effectiveOn = day("2026-09-01"))
        network.reissue(second, third, effectiveOn = day("2026-11-01"))

        network.inquire(visa, day("2026-08-01")) shouldBe AccountUpdate.NewAccount(second)
        network.inquire(visa, day("2026-10-01")) shouldBe
            AccountUpdate.NewAccount(second.copy(expiry = CardExpiry.parse("09/31")))
        network.inquire(visa, asOf) shouldBe AccountUpdate.NewAccount(third)
        network.inquire(second, asOf) shouldBe AccountUpdate.NewAccount(third)
    }

    test("a closure or opt-out anywhere along the chain ends it") {
        val network = SimulatedCardNetwork()
        val replacement = card("tok_synthetic_b7", expiry = "09/30")
        val other = card("tok_synthetic_q2")
        network.reissue(visa, replacement, effectiveOn = day("2026-11-01"))
        network.close(replacement, effectiveOn = day("2026-11-20"))
        network.optOut(other, effectiveOn = day("2026-11-20"))

        network.inquire(visa, asOf) shouldBe AccountUpdate.AccountClosed
        network.inquire(other, asOf) shouldBe AccountUpdate.ContactCardholder
    }

    test("same-day events apply in the order they were recorded") {
        val network = SimulatedCardNetwork()
        network.renew(visa, CardExpiry.parse("03/30"), effectiveOn = day("2026-12-01"))
        network.close(visa, effectiveOn = day("2026-12-01"))

        network.inquire(visa, asOf) shouldBe AccountUpdate.AccountClosed
    }

    test("a replacement token can't be reused, which keeps chains acyclic") {
        val network = SimulatedCardNetwork()
        val replacement = card("tok_synthetic_b7")
        network.reissue(visa, replacement)

        shouldThrow<IllegalArgumentException> { network.reissue(card("tok_synthetic_z1"), replacement) }
        shouldThrow<IllegalArgumentException> { network.reissue(replacement, visa) }
        shouldThrow<IllegalArgumentException> { network.reissue(visa, visa) }
    }

    test("real-time inquiries use the network clock") {
        val clock = MutableClock(at("2026-12-01T12:00:00Z"))
        val network = SimulatedCardNetwork(clock = clock)
        network.renew(visa, CardExpiry.parse("03/30"), effectiveOn = day("2026-12-02"))
        val realTime: RealTimeAccountUpdater = network

        realTime.inquire(visa) shouldBe AccountUpdate.NoChange
        clock.advance(Duration.ofDays(1))
        realTime.inquire(visa) shouldBe AccountUpdate.NewExpiry(CardExpiry.parse("03/30"))
    }

    test("listeners receive each event as it is recorded until they unsubscribe") {
        val network = SimulatedCardNetwork()
        val received = mutableListOf<AccountUpdate>()
        val subscription = network.subscribe { received += it.update }
        val replacement = card("tok_synthetic_b7", expiry = "09/30")

        network.reissue(visa, replacement)
        network.close(card("tok_synthetic_q2"))
        subscription.close()
        network.optOut(card("tok_synthetic_q3"))

        received shouldBe listOf(AccountUpdate.NewAccount(replacement), AccountUpdate.AccountClosed)
        network.size shouldBe 3
    }

    test("an event is recorded even when a listener throws") {
        val network = SimulatedCardNetwork()
        network.subscribe { error("listener failed") }

        shouldThrow<IllegalStateException> { network.close(visa, day("2026-12-01")) }
        network.inquire(visa, asOf) shouldBe AccountUpdate.AccountClosed
    }
})
