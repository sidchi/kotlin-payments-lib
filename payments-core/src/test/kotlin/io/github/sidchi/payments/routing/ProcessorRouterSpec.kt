package io.github.sidchi.payments.routing

import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.Currency
import io.github.sidchi.payments.domain.DeclineReason
import io.github.sidchi.payments.domain.FailureReason
import io.github.sidchi.payments.domain.Money
import io.github.sidchi.payments.gateway.GatewayCapabilities
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.github.sidchi.payments.idempotency.testing.SampleCharges
import io.github.sidchi.payments.retry.approve
import io.github.sidchi.payments.retry.decline
import io.github.sidchi.payments.retry.fail
import io.github.sidchi.payments.retry.timedOut
import io.github.sidchi.payments.retry.unavailable
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Duration

class ProcessorRouterSpec : FunSpec({
    val request = SampleCharges.request()
    val key = request.idempotencyKey
    val primaryId = ProcessorId("primary")
    val secondaryId = ProcessorId("secondary")

    fun router(
        vararg routes: ScriptedProcessor,
        policy: FallbackPolicy = FallbackPolicy(),
        breakers: CircuitBreakerRegistry = CircuitBreakerRegistry(),
        pins: RoutePins = InMemoryRoutePins(),
    ) = ProcessorRouter(routes.toList(), breakers, policy, pins)

    fun RoutingOutcome.path() = steps.map { step ->
        when (step) {
            is RouteStep.Attempted -> "${step.processorId}:${step.result::class.simpleName}"
            is RouteStep.Skipped -> "${step.processorId}:${step.reason}"
        }
    }

    context("cascading") {
        test("an approval at the primary never touches the secondary") {
            val primary = ScriptedProcessor("primary", approve)
            val secondary = ScriptedProcessor("secondary", approve)

            val outcome = router(primary, secondary).route(request)

            outcome.result.shouldBeInstanceOf<ChargeResult.Approved>()
            outcome.processorId shouldBe primaryId
            outcome.cascaded shouldBe false
            secondary.charges.shouldBeEmpty()
        }

        test("a 503 cascades to the secondary under the caller's key") {
            val primary = ScriptedProcessor("primary", unavailable)
            val secondary = ScriptedProcessor("secondary", approve)

            val outcome = router(primary, secondary).route(request)

            outcome.result.shouldBeInstanceOf<ChargeResult.Approved>()
            outcome.processorId shouldBe secondaryId
            outcome.cascaded shouldBe true
            outcome.path() shouldContainExactly listOf("primary:Failed", "secondary:Approved")
            secondary.charges shouldContainExactly listOf(key)
        }

        test("a 429 cascades") {
            val secondary = ScriptedProcessor("secondary", approve)
            router(ScriptedProcessor("primary", fail(FailureReason.RATE_LIMITED)), secondary).route(request)
            secondary.charges shouldContainExactly listOf(key)
        }

        test("an issuer-unavailable decline cascades; an insufficient-funds decline does not") {
            val secondary = ScriptedProcessor("secondary", approve)
            val viaIssuerOutage = router(
                ScriptedProcessor("primary", decline(DeclineReason.IssuerUnavailable)),
                secondary,
            ).route(request)
            viaIssuerOutage.processorId shouldBe secondaryId

            val other = ScriptedProcessor("secondary", approve)
            val viaFunds = router(ScriptedProcessor("primary", decline(DeclineReason.InsufficientFunds)), other)
                .route(request)
            viaFunds.result.shouldBeInstanceOf<ChargeResult.Declined>()
            other.charges.shouldBeEmpty()
        }

        test("a hard decline does not cascade") {
            val secondary = ScriptedProcessor("secondary", approve)
            router(ScriptedProcessor("primary", decline(DeclineReason.StolenCard)), secondary).route(request)
            secondary.charges.shouldBeEmpty()
        }

        test("maxProcessorsAttempted caps the cascade") {
            val third = ScriptedProcessor("third", approve)
            val outcome = router(
                ScriptedProcessor("primary", unavailable),
                ScriptedProcessor("secondary", unavailable),
                third,
                policy = FallbackPolicy(maxProcessorsAttempted = 2),
            ).route(request)

            outcome.attempts.size shouldBe 2
            outcome.result.shouldBeInstanceOf<ChargeResult.Failed>().reason shouldBe
                FailureReason.PROCESSOR_UNAVAILABLE
            third.charges.shouldBeEmpty()
        }

        test("an issuer decline is preferred over a later processor error") {
            val outcome = router(
                ScriptedProcessor("primary", decline(DeclineReason.IssuerUnavailable)),
                ScriptedProcessor("secondary", unavailable),
            ).route(request)

            outcome.result.shouldBeInstanceOf<ChargeResult.Declined>()
            outcome.processorId shouldBe primaryId
        }

        test("an unknown outcome after a decline is returned as is, so it gets looked up") {
            val outcome = router(
                ScriptedProcessor("primary", decline(DeclineReason.IssuerUnavailable)),
                ScriptedProcessor("secondary", timedOut),
            ).route(request)

            outcome.result.shouldBeInstanceOf<ChargeResult.Failed>().reason shouldBe FailureReason.TIMEOUT
            outcome.processorId shouldBe secondaryId
        }
    }

    context("unknown outcomes pin the key") {
        test("a timeout does not cascade and pins the key to the processor that timed out") {
            val pins = InMemoryRoutePins()
            val secondary = ScriptedProcessor("secondary", approve)

            val outcome = router(ScriptedProcessor("primary", timedOut), secondary, pins = pins).route(request)

            outcome.result.shouldBeInstanceOf<ChargeResult.Failed>().reason shouldBe FailureReason.TIMEOUT
            secondary.charges.shouldBeEmpty()
            pins.pinnedTo(key) shouldBe primaryId
        }

        test("a pinned key goes back only to its processor, even when a preferred one is healthy") {
            val pins = InMemoryRoutePins().apply { pin(key, secondaryId) }
            val primary = ScriptedProcessor("primary", approve)
            val secondary = ScriptedProcessor("secondary", approve)

            val outcome = router(primary, secondary, pins = pins).route(request)

            outcome.processorId shouldBe secondaryId
            outcome.path() shouldContainExactly listOf("primary:PINNED_ELSEWHERE", "secondary:Approved")
            primary.charges.shouldBeEmpty()
            pins.pinnedTo(key).shouldBeNull()
        }

        test("a pinned key stays pinned through known failures and never fails over") {
            val pins = InMemoryRoutePins().apply { pin(key, primaryId) }
            val secondary = ScriptedProcessor("secondary", approve)

            val outcome = router(ScriptedProcessor("primary", unavailable), secondary, pins = pins).route(request)

            outcome.result.shouldBeInstanceOf<ChargeResult.Failed>()
            secondary.charges.shouldBeEmpty()
            pins.pinnedTo(key) shouldBe primaryId
        }

        test("a pinned processor with an open circuit fails fast instead of failing over") {
            val pins = InMemoryRoutePins().apply { pin(key, primaryId) }
            val breakers = CircuitBreakerRegistry(defaultConfig = tripAfter(1))
            breakers.breakerFor(primaryId).let { it.record(it.tryAcquire()!!, HealthSignal.FAILURE) }
            val primary = ScriptedProcessor("primary", approve)
            val secondary = ScriptedProcessor("secondary", approve)

            val outcome = router(primary, secondary, breakers = breakers, pins = pins).route(request)

            outcome.result.shouldBeInstanceOf<ChargeResult.Failed>().reason shouldBe
                FailureReason.PROCESSOR_UNAVAILABLE
            outcome.processorId.shouldBeNull()
            primary.charges.shouldBeEmpty()
            secondary.charges.shouldBeEmpty()
        }

        test("a key pinned to a processor that is no longer configured is not sent anywhere") {
            val pins = InMemoryRoutePins().apply { pin(key, ProcessorId("retired")) }
            val primary = ScriptedProcessor("primary", approve)

            val outcome = router(primary, pins = pins).route(request)

            outcome.result.shouldBeInstanceOf<ChargeResult.Failed>().reason shouldBe
                FailureReason.PROCESSOR_UNAVAILABLE
            primary.charges.shouldBeEmpty()
        }
    }

    context("lookup") {
        test("a pinned key is looked up only at its processor, and a decision unpins it") {
            val pins = InMemoryRoutePins().apply { pin(key, secondaryId) }
            val primary = ScriptedProcessor("primary", approve)
            val secondary = ScriptedProcessor("secondary", approve).apply { recorded[key] = approve(key) }

            router(primary, secondary, pins = pins).lookup(key).shouldBeInstanceOf<ChargeResult.Approved>()

            primary.lookups.shouldBeEmpty()
            pins.size shouldBe 0
        }

        test("a pinned key with nothing recorded stays pinned") {
            val pins = InMemoryRoutePins().apply { pin(key, primaryId) }
            router(ScriptedProcessor("primary", approve), pins = pins).lookup(key).shouldBeNull()
            pins.pinnedTo(key) shouldBe primaryId
        }

        test("an unpinned key prefers an approval anywhere over a decline") {
            val primary = ScriptedProcessor("primary", approve).apply {
                recorded[key] = decline(DeclineReason.IssuerUnavailable)(key)
            }
            val secondary = ScriptedProcessor("secondary", approve).apply { recorded[key] = approve(key) }

            router(primary, secondary).lookup(key).shouldBeInstanceOf<ChargeResult.Approved>()
        }

        test("recorded failures are not decisions") {
            val primary = ScriptedProcessor("primary", approve).apply { recorded[key] = timedOut(key) }
            router(primary).lookup(key).shouldBeNull()
        }
    }

    context("capabilities and circuits") {
        val jpy = request.copy(amount = Money.of("2000", Currency.JPY), settlementCurrency = Currency.USD)
        val usdOnly = GatewayCapabilities.all().copy(presentmentCurrencies = setOf(Currency.USD))

        test("unsupported processors are skipped without using a breaker permit or an attempt") {
            val breakers = CircuitBreakerRegistry(defaultConfig = tripAfter(1))
            val primary = ScriptedProcessor("primary", approve, capabilities = usdOnly)
            val secondary = ScriptedProcessor("secondary", approve)

            val outcome = router(
                primary,
                secondary,
                breakers = breakers,
                policy = FallbackPolicy(maxProcessorsAttempted = 1),
            ).route(jpy)

            outcome.path() shouldContainExactly listOf("primary:UNSUPPORTED", "secondary:Approved")
            primary.charges.shouldBeEmpty()
            breakers.breakerFor(primaryId).snapshot().bufferedCalls shouldBe 0
        }

        test("when no processor supports the request the result is INVALID_REQUEST") {
            val outcome = router(ScriptedProcessor("primary", approve, capabilities = usdOnly)).route(jpy)

            val failed = outcome.result.shouldBeInstanceOf<ChargeResult.Failed>()
            failed.reason shouldBe FailureReason.INVALID_REQUEST
            failed.message shouldContain "presentment currency JPY"
        }

        test("an open circuit is skipped, and the next processor takes the charge") {
            val clock = MutableClock()
            val breakers = CircuitBreakerRegistry(defaultConfig = tripAfter(2), clock = clock)
            val primary = ScriptedProcessor("primary", unavailable)
            val secondary = ScriptedProcessor("secondary", approve)
            val router = router(primary, secondary, breakers = breakers)

            repeat(2) { router.route(request) }
            val third = router.route(request)

            primary.charges.size shouldBe 2
            third.path() shouldContainExactly listOf("primary:CIRCUIT_OPEN", "secondary:Approved")
            breakers.breakerFor(primaryId).state shouldBe CircuitState.OPEN
        }

        test("the open circuit probes again after its open period") {
            val clock = MutableClock()
            val config = tripAfter(1).copy(openDuration = Duration.ofSeconds(30))
            val breakers = CircuitBreakerRegistry(defaultConfig = config, clock = clock)
            val primary = ScriptedProcessor("primary", unavailable, approve)
            val router = router(primary, ScriptedProcessor("secondary", approve), breakers = breakers)

            router.route(request)
            clock.advance(Duration.ofSeconds(30))
            val probe = router.route(request)

            probe.processorId shouldBe primaryId
            breakers.breakerFor(primaryId).state shouldBe CircuitState.CLOSED
        }

        test("every circuit open means PROCESSOR_UNAVAILABLE without calling anyone") {
            val breakers = CircuitBreakerRegistry(defaultConfig = tripAfter(1))
            listOf(primaryId, secondaryId).forEach { id ->
                breakers.breakerFor(id).let { it.record(it.tryAcquire()!!, HealthSignal.FAILURE) }
            }
            val primary = ScriptedProcessor("primary", approve)

            val outcome = router(primary, ScriptedProcessor("secondary", approve), breakers = breakers).route(request)

            outcome.result.shouldBeInstanceOf<ChargeResult.Failed>().reason shouldBe
                FailureReason.PROCESSOR_UNAVAILABLE
            outcome.attempts.shouldBeEmpty()
            primary.charges.shouldBeEmpty()
        }

        test("declines keep a processor's circuit closed") {
            val breakers = CircuitBreakerRegistry(defaultConfig = tripAfter(3))
            val declining = ScriptedProcessor("primary", decline(DeclineReason.InsufficientFunds))
            val router = router(declining, breakers = breakers)

            repeat(10) { router.route(request) }

            breakers.breakerFor(primaryId).state shouldBe CircuitState.CLOSED
        }

        test("an exception from a gateway propagates and frees the half-open probe") {
            val clock = MutableClock()
            val config = tripAfter(1).copy(openDuration = Duration.ofSeconds(1))
            val breakers = CircuitBreakerRegistry(defaultConfig = config, clock = clock)
            val breaker = breakers.breakerFor(primaryId)
            breaker.record(breaker.tryAcquire()!!, HealthSignal.FAILURE)
            clock.advance(Duration.ofSeconds(1))
            val exploding = ScriptedProcessor("primary", { error("bug in adapter") })

            shouldThrow<IllegalStateException> { router(exploding, breakers = breakers).route(request) }

            breaker.state shouldBe CircuitState.HALF_OPEN
            (breaker.tryAcquire() != null) shouldBe true
        }
    }

    context("construction") {
        test("needs at least one route") {
            shouldThrow<IllegalArgumentException> { ProcessorRouter(emptyList()) }
        }

        test("rejects duplicate processor ids") {
            shouldThrow<IllegalArgumentException> {
                ProcessorRouter(listOf(ScriptedProcessor("primary", approve), ScriptedProcessor("primary", approve)))
            }
        }

        test("advertises the union of its routes' capabilities") {
            val usd = GatewayCapabilities.all().copy(presentmentCurrencies = setOf(Currency.USD))
            val eur = GatewayCapabilities.all().copy(presentmentCurrencies = setOf(Currency.EUR))
            val router = router(
                ScriptedProcessor("primary", approve, capabilities = usd),
                ScriptedProcessor("secondary", approve, capabilities = eur),
            )
            router.capabilities.presentmentCurrencies shouldBe setOf(Currency.USD, Currency.EUR)
        }
    }
})
