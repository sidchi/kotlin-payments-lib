package io.github.sidchi.payments.examples

import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.Currency
import io.github.sidchi.payments.domain.Money
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.gateway.mock.MockTokens
import io.github.sidchi.payments.idempotency.IdempotentOutcome
import io.github.sidchi.payments.retry.RetryOutcome
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class ExamplesSpec : FunSpec({
    val now = Instant.parse("2026-12-01T09:00:00Z")
    fun example() = RenewalExample(Clock.fixed(now, ZoneOffset.UTC))

    test("routing cascades from the failing processor to the healthy one") {
        val routed = example().route(SampleRequests.renewal("sub_1:renewal:2026-12"))

        routed.result.shouldBeInstanceOf<ChargeResult.Approved>()
        routed.cascaded shouldBe true
        routed.processorId shouldBe ProcessorId("tessera")
    }

    test("a repeated key replays the first result instead of charging again") {
        val example = example()
        val request = SampleRequests.renewal("sub_2:renewal:2026-12")

        val first = example.chargeOnce(request)
        val second = example.chargeOnce(request)

        val executed = first.shouldBeInstanceOf<IdempotentOutcome.Executed>()
        val replayed = second.shouldBeInstanceOf<IdempotentOutcome.Replayed>()
        replayed.result shouldBe executed.result
    }

    test("dunning a successful renewal ends in one approved attempt") {
        val outcome = example().dun(SampleRequests.renewal("sub_3:renewal:2026-12"))

        val succeeded = outcome.shouldBeInstanceOf<RetryOutcome.Succeeded>()
        succeeded.history.chargeAttempts shouldBe 1
    }

    // A magic token is answered by the first processor, Meridian, so the raw code is in Meridian's ISO 8583 dialect.
    test("insufficient funds is scheduled for later rather than retried in-process") {
        val request = SampleRequests.renewal("sub_4:renewal:2026-12", token = MockTokens.decline("51"))

        val outcome = example().dun(request)

        val scheduled = outcome.shouldBeInstanceOf<RetryOutcome.Scheduled>()
        scheduled.nextAttemptAt.isAfter(now) shouldBe true
    }

    test("conversion rounds to the target currency's minor unit") {
        val example = MultiCurrencyExample()

        example.euroToDollars().converted shouldBe Money.of("21.67", Currency.USD)
        example.euroToYen().converted shouldBe Money.ofMinor(3245, Currency.JPY)
    }
})
