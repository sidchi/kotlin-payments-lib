package io.github.sidchi.payments.compliance

import io.github.sidchi.payments.domain.CardBrand
import io.github.sidchi.payments.domain.ChargeInitiator
import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.Currency
import io.github.sidchi.payments.domain.Decline
import io.github.sidchi.payments.domain.DeclineReason
import io.github.sidchi.payments.domain.FailureReason
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.domain.Money
import io.github.sidchi.payments.gateway.GatewayCapabilities
import io.github.sidchi.payments.gateway.PaymentGateway
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.idempotency.IdempotentChargeExecutor
import io.github.sidchi.payments.idempotency.IdempotentOutcome
import io.github.sidchi.payments.idempotency.InMemoryIdempotencyStore
import io.github.sidchi.payments.idempotency.Persistence
import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.github.sidchi.payments.idempotency.testing.SampleCharges
import io.github.sidchi.payments.retry.ExponentialBackoff
import io.github.sidchi.payments.retry.Jitter
import io.github.sidchi.payments.retry.RetryEngine
import io.github.sidchi.payments.retry.RetryOutcome
import io.github.sidchi.payments.retry.RetryPolicy
import io.github.sidchi.payments.retry.StopReason
import io.github.sidchi.payments.routing.CircuitBreakerConfig
import io.github.sidchi.payments.routing.CircuitBreakerRegistry
import io.github.sidchi.payments.routing.CircuitState
import io.github.sidchi.payments.routing.ProcessorRouter
import io.github.sidchi.payments.time.Sleeper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Duration

class ReattemptGuardSpec : FunSpec({
    val twoPerDay = ReattemptLimits(
        byBrand = emptyMap<CardBrand, List<AttemptLimit>>(),
        fallback = listOf(AttemptLimit(2, Duration.ofDays(1))),
    )

    fun request(key: String) = SampleCharges.request(key = key)

    fun declining(reason: DeclineReason): (IdempotencyKey) -> ChargeResult =
        { ChargeResult.Declined(it, Decline(reason)) }

    fun failing(reason: FailureReason): (IdempotencyKey) -> ChargeResult = { ChargeResult.Failed(it, reason) }

    val approving: (IdempotencyKey) -> ChargeResult =
        { ChargeResult.Approved(it, "ch_synthetic", Money.of("19.99", Currency.USD)) }
    val insufficientFunds = declining(DeclineReason.InsufficientFunds)

    class FakeProcessor(id: String, var answer: (IdempotencyKey) -> ChargeResult) : PaymentGateway {
        val sent = mutableListOf<IdempotencyKey>()
        override val processorId: ProcessorId = ProcessorId(id)
        override val capabilities: GatewayCapabilities = GatewayCapabilities.all()

        override fun charge(request: ChargeRequest): ChargeResult {
            sent += request.idempotencyKey
            return answer(request.idempotencyKey)
        }

        override fun lookup(idempotencyKey: IdempotencyKey): ChargeResult? = null
    }

    fun guard(
        processor: PaymentGateway,
        clock: MutableClock = MutableClock(),
        ledger: AttemptLedger = InMemoryAttemptLedger(),
    ) = processor.withReattemptGuard(ledger, twoPerDay, clock)

    fun ChargeResult.shouldBeBlocked() {
        shouldBeInstanceOf<ChargeResult.Failed>().reason shouldBe FailureReason.REATTEMPT_BLOCKED
    }

    test("declines count against the card across different keys, and the next charge is not sent") {
        val processor = FakeProcessor("meridian", insufficientFunds)
        val gateway = guard(processor)
        gateway.charge(request("sub_1:dec"))
        gateway.charge(request("sub_2:dec"))

        gateway.charge(request("sub_3:dec")).shouldBeBlocked()
        processor.sent.map { it.value } shouldContainExactly listOf("sub_1:dec", "sub_2:dec")
    }

    test("the card can be charged again once the window has passed") {
        val clock = MutableClock()
        val gateway = guard(FakeProcessor("meridian", insufficientFunds), clock)
        repeat(2) { gateway.charge(request("k$it")) }

        clock.advance(Duration.ofDays(1))
        gateway.charge(request("k-next")).shouldBeInstanceOf<ChargeResult.Declined>()
    }

    listOf(
        FailureReason.PROCESSOR_UNAVAILABLE,
        FailureReason.RATE_LIMITED,
        FailureReason.INVALID_REQUEST,
    ).forEach { reason ->
        test("$reason does not use up the allowance") {
            val processor = FakeProcessor("meridian", failing(reason))
            val gateway = guard(processor)
            repeat(10) { gateway.charge(request("k$it")) }

            processor.sent.size shouldBe 10
        }
    }

    listOf(FailureReason.TIMEOUT, FailureReason.NETWORK_ERROR).forEach { reason ->
        test("$reason uses up the allowance, but its same-key resend is still admitted") {
            val processor = FakeProcessor("meridian", failing(reason))
            val gateway = guard(processor)
            gateway.charge(request("k0"))
            gateway.charge(request("k1"))

            gateway.charge(request("k2")).shouldBeBlocked()
            processor.answer = approving
            gateway.charge(request("k1")).shouldBeInstanceOf<ChargeResult.Approved>()
        }
    }

    test("an exception from the processor adapter counts as an attempt") {
        val processor = FakeProcessor("meridian") { error("adapter bug after the request was written") }
        val gateway = guard(processor)
        repeat(2) { shouldThrow<IllegalStateException> { gateway.charge(request("k$it")) } }

        gateway.charge(request("k2")).shouldBeBlocked()
    }

    ReattemptGuard.DEFAULT_NEVER_RETRY.forEach { reason ->
        test("$reason locks the card after one decline") {
            val processor = FakeProcessor("meridian", declining(reason))
            val gateway = guard(processor)
            gateway.charge(request("k0"))

            gateway.charge(request("k1")).shouldBeBlocked()
            processor.sent.size shouldBe 1
        }
    }

    listOf(DeclineReason.ExpiredCard, DeclineReason.Unknown).forEach { reason ->
        test("$reason counts but does not lock the card") {
            val processor = FakeProcessor("meridian", declining(reason))
            val gateway = guard(processor)
            gateway.charge(request("k0"))

            gateway.charge(request("k1")).shouldBeInstanceOf<ChargeResult.Declined>()
        }
    }

    test("customer-initiated charges are not limited") {
        val processor = FakeProcessor("meridian", insufficientFunds)
        val gateway = guard(processor)
        repeat(2) { gateway.charge(request("k$it")) }

        gateway.charge(request("on-session").copy(initiator = ChargeInitiator.CUSTOMER))
            .shouldBeInstanceOf<ChargeResult.Declined>()
    }

    test("the diagnostic message never contains the token") {
        val gateway = guard(FakeProcessor("meridian", insufficientFunds))
        repeat(2) { gateway.charge(request("k$it")) }

        val message = gateway.charge(request("k2")).shouldBeInstanceOf<ChargeResult.Failed>().message.orEmpty()
        message shouldContain "reattempt limit reached"
        message shouldNotContain SampleCharges.card.token
    }

    test("a retry run stops with REATTEMPT_BLOCKED without sleeping or re-trying") {
        val clock = MutableClock()
        val processor = FakeProcessor("meridian", declining(DeclineReason.ProcessingError))
        val policy = RetryPolicy(
            softDeclineBackoff = mapOf(
                DeclineReason.ProcessingError to
                    ExponentialBackoff(Duration.ofMillis(10), Duration.ofSeconds(1), 10, jitter = Jitter.NONE),
            ),
        )
        val sleeper = Sleeper { clock.advance(it) }
        val outcome = RetryEngine(guard(processor, clock), policy, clock, sleeper).execute(request("sub_1:renewal"))

        outcome.shouldBeInstanceOf<RetryOutcome.GaveUp>().reason shouldBe StopReason.REATTEMPT_BLOCKED
        processor.sent.size shouldBe 2
    }

    test("under a router, a cascade to a second processor counts as a second attempt") {
        val clock = MutableClock()
        val ledger = InMemoryAttemptLedger()
        val primary = FakeProcessor("meridian", declining(DeclineReason.IssuerUnavailable))
        val secondary = FakeProcessor("tessera", declining(DeclineReason.IssuerUnavailable))
        val router = ProcessorRouter(listOf(primary, secondary).map { guard(it, clock, ledger) })

        router.charge(request("k0"))
        primary.sent.size shouldBe 1
        secondary.sent.size shouldBe 1
        router.charge(request("k1")).shouldBeBlocked()
    }

    test("blocked charges don't trip the processor's circuit breaker") {
        val breakers = CircuitBreakerRegistry(
            CircuitBreakerConfig(failureRateThreshold = 0.5, slidingWindowSize = 4, minimumCalls = 4),
        )
        val processor = FakeProcessor("meridian", declining(DeclineReason.StolenCard))
        val router = ProcessorRouter(listOf(guard(processor)), breakers)
        router.charge(request("k0"))

        repeat(20) { router.charge(request("blocked-$it")).shouldBeBlocked() }
        breakers.breakerFor(ProcessorId("meridian")).state shouldBe CircuitState.CLOSED
    }

    test("the idempotency executor releases a blocked key so it can run after the window") {
        val clock = MutableClock()
        val processor = FakeProcessor("meridian", insufficientFunds)
        val gateway = guard(processor, clock)
        repeat(2) { gateway.charge(request("k$it")) }
        val executor = IdempotentChargeExecutor(InMemoryIdempotencyStore(clock))
        val renewal = request("sub_1:renewal:2027-01")

        val blocked = executor.execute(renewal) { req, _ -> gateway.charge(req) }
        blocked.shouldBeInstanceOf<IdempotentOutcome.Executed>().persistence shouldBe Persistence.RELEASED

        clock.advance(Duration.ofDays(1))
        processor.answer = approving
        val later = executor.execute(renewal) { req, _ -> gateway.charge(req) }
        later.shouldBeInstanceOf<IdempotentOutcome.Executed>().result.shouldBeInstanceOf<ChargeResult.Approved>()
    }
})
