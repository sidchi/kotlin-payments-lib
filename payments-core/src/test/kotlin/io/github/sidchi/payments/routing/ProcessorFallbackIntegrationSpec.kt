package io.github.sidchi.payments.routing

import io.github.sidchi.payments.domain.CardBrand
import io.github.sidchi.payments.domain.CardExpiry
import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.domain.TokenizedCard
import io.github.sidchi.payments.gateway.PaymentGateway
import io.github.sidchi.payments.gateway.mock.FaultRates
import io.github.sidchi.payments.gateway.mock.MockProcessorConfig
import io.github.sidchi.payments.gateway.mock.MockProcessors
import io.github.sidchi.payments.gateway.mock.MockTokens
import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.github.sidchi.payments.idempotency.testing.SampleCharges
import io.github.sidchi.payments.retry.AttemptSource
import io.github.sidchi.payments.retry.RetryEngine
import io.github.sidchi.payments.retry.RetryOutcome
import io.github.sidchi.payments.retry.RetryPolicy
import io.github.sidchi.payments.time.Sleeper
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * End to end: [RetryEngine] over a [ProcessorRouter] over the two mock processors. The router fails over within an
 * attempt; the engine retries across attempts; together they never charge a card twice.
 */
class ProcessorFallbackIntegrationSpec : FunSpec({
    fun card(token: String) = TokenizedCard(token, CardBrand.VISA, "4242", CardExpiry(month = 12, year = 2028))

    fun ChargeRequest.withToken(token: String) = copy(paymentMethod = card(token))

    /** Counts calls, so a test can prove a processor was never contacted. */
    class Counting(private val delegate: PaymentGateway) : PaymentGateway by delegate {
        val charges = AtomicInteger()

        override fun charge(request: ChargeRequest): ChargeResult {
            charges.incrementAndGet()
            return delegate.charge(request)
        }
    }

    val down = MockProcessorConfig(
        capabilities = MockProcessors.MERIDIAN_CAPABILITIES,
        faults = FaultRates(unavailable = 1.0),
    )

    test("a Meridian outage fails over to Tessera, then its circuit stops sending it traffic") {
        val clock = MutableClock()
        val meridian = Counting(MockProcessors.meridian(down, sleeper = Sleeper.NONE))
        val tessera = MockProcessors.tessera(sleeper = Sleeper.NONE)
        val breakers = CircuitBreakerRegistry(defaultConfig = tripAfter(3), clock = clock)
        val router = ProcessorRouter(listOf(meridian, tessera), breakers)

        val outcomes = (1..10).map { n ->
            router.route(SampleCharges.request(key = "sub_synthetic_$n:renewal:2026-12"))
        }

        outcomes.forEach { it.result.shouldBeInstanceOf<ChargeResult.Approved>() }
        outcomes.map { it.processorId?.value }.toSet() shouldBe setOf("tessera")
        meridian.charges.get() shouldBe 3
        outcomes.drop(3).forEach { it.steps.first().shouldBeInstanceOf<RouteStep.Skipped>() }
        breakers.breakerFor(meridian.processorId).state shouldBe CircuitState.OPEN
    }

    test("a timeout that charged the card resolves by lookup at the same processor: exactly one charge") {
        val clock = MutableClock()
        val meridian = Counting(MockProcessors.meridian(sleeper = Sleeper.NONE))
        val tessera = Counting(MockProcessors.tessera(sleeper = Sleeper.NONE))
        val pins = InMemoryRoutePins()
        val router = ProcessorRouter(listOf(meridian, tessera), pins = pins)
        val engine = RetryEngine(router, RetryPolicy(), clock, sleeper = { clock.advance(it) }, random = Random(7))
        val request = SampleCharges.request().withToken(MockTokens.TIMEOUT_AFTER_PROCESSING)

        val outcome = engine.execute(request)

        outcome.shouldBeInstanceOf<RetryOutcome.Succeeded>()
        outcome.history.attempts.map { it.source } shouldContainExactly
            listOf(AttemptSource.CHARGE, AttemptSource.LOOKUP)
        meridian.charges.get() shouldBe 1
        tessera.charges.get() shouldBe 0
        tessera.lookup(request.idempotencyKey).shouldBeNull()
        pins.size shouldBe 0
    }

    test("an issuer outage at Meridian is retried at Tessera within the same attempt") {
        val clock = MutableClock()
        val issuerDown = MockProcessors.MERIDIAN_CAPABILITIES.let {
            MockProcessorConfig(capabilities = it, declineRate = 1.0, declineCodes = mapOf("91" to 1))
        }
        val meridian = MockProcessors.meridian(issuerDown, sleeper = Sleeper.NONE)
        val tessera = MockProcessors.tessera(sleeper = Sleeper.NONE)
        val engine = RetryEngine(ProcessorRouter(listOf(meridian, tessera)), clock = clock, sleeper = Sleeper.NONE)

        val outcome = engine.execute(SampleCharges.request())

        val succeeded = outcome.shouldBeInstanceOf<RetryOutcome.Succeeded>()
        succeeded.history.attempts.size shouldBe 1
        succeeded.result.chargeId shouldBe tessera.lookup(IdempotencyKey("sub_synthetic_1:renewal:2026-12"))
            .shouldBeInstanceOf<ChargeResult.Approved>().chargeId
    }

    test("an Amex card only Meridian accepts is not failed over to Tessera") {
        val meridian = MockProcessors.meridian(down, sleeper = Sleeper.NONE)
        val tessera = Counting(MockProcessors.tessera(sleeper = Sleeper.NONE))
        val amex = SampleCharges.request()
            .copy(paymentMethod = TokenizedCard("tok_synthetic_amex", CardBrand.AMEX, "0005", CardExpiry(1, 2029)))

        val outcome = ProcessorRouter(listOf(meridian, tessera)).route(amex)

        outcome.result.shouldBeInstanceOf<ChargeResult.Failed>()
        outcome.steps.filterIsInstance<RouteStep.Skipped>().map { it.reason } shouldContainExactly
            listOf(SkipReason.UNSUPPORTED)
        tessera.charges.get() shouldBe 0
        outcome.steps.filterIsInstance<RouteStep.Attempted>().map { it.processorId.value } shouldContainExactly
            listOf("meridian")
    }
})
