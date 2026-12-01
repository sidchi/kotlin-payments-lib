package io.github.sidchi.payments.retry

import io.github.sidchi.payments.domain.CardBrand
import io.github.sidchi.payments.domain.CardExpiry
import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.DeclineReason
import io.github.sidchi.payments.domain.FailureReason
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.domain.TokenizedCard
import io.github.sidchi.payments.gateway.PaymentGateway
import io.github.sidchi.payments.gateway.mock.MockProcessors
import io.github.sidchi.payments.gateway.mock.MockTokens
import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.github.sidchi.payments.idempotency.testing.SampleCharges
import io.github.sidchi.payments.time.Sleeper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Duration
import kotlin.random.Random

class RetryEngineSpec : FunSpec({
    val request = SampleCharges.request()
    val base = request.idempotencyKey
    val fastFailures = RetryPolicy(
        failureBackoff = ExponentialBackoff(Duration.ofMillis(100), Duration.ofSeconds(1), 3, jitter = Jitter.NONE),
    )

    fun engine(
        gateway: PaymentGateway,
        clock: MutableClock,
        sleeper: Sleeper = ClockSleeper(clock),
        policy: RetryPolicy = fastFailures,
        seed: Long = 1,
    ) = RetryEngine(gateway, policy, clock, sleeper, random = Random(seed))

    test("an approval on the first attempt returns immediately") {
        val clock = MutableClock()
        val sleeper = ClockSleeper(clock)
        val outcome = engine(ScriptedGateway(approve), clock, sleeper).execute(request)

        outcome.shouldBeInstanceOf<RetryOutcome.Succeeded>()
        outcome.history.attempts.size shouldBe 1
        outcome.history.stopReason shouldBe StopReason.APPROVED
        sleeper.waits.shouldBeEmpty()
    }

    test("processor errors are retried in-process with backoff under the same key") {
        val clock = MutableClock()
        val sleeper = ClockSleeper(clock)
        val gateway = ScriptedGateway(unavailable, fail(FailureReason.RATE_LIMITED), approve)
        val policy = RetryPolicy(
            failureBackoff = fastFailures.failureBackoff,
            rateLimitBackoff =
                ExponentialBackoff(Duration.ofSeconds(1), Duration.ofSeconds(8), 3, jitter = Jitter.NONE),
        )

        val outcome = engine(gateway, clock, sleeper, policy).execute(request)

        outcome.shouldBeInstanceOf<RetryOutcome.Succeeded>()
        // Second failure in a row, so the rate-limit backoff is at its second step.
        sleeper.waits shouldContainExactly listOf(Duration.ofMillis(100), Duration.ofSeconds(2))
        gateway.charges.map { it.idempotencyKey } shouldContainExactly listOf(base, base, base)
        gateway.lookups.shouldBeEmpty()
    }

    test("after a timeout the charge is looked up, not re-sent, when the processor has it") {
        val clock = MutableClock()
        val gateway = ScriptedGateway(timeout)
        gateway.recorded[base] = approve(base)

        val outcome = engine(gateway, clock).execute(request)

        outcome.shouldBeInstanceOf<RetryOutcome.Succeeded>()
        gateway.charges.size shouldBe 1
        gateway.lookups shouldContainExactly listOf(base)
        outcome.history.attempts.map { it.source } shouldContainExactly
            listOf(AttemptSource.CHARGE, AttemptSource.LOOKUP)
        outcome.history.chargeAttempts shouldBe 1
    }

    test("after a timeout the same key is re-sent when the processor has no record") {
        val clock = MutableClock()
        val gateway = ScriptedGateway(timeout, approve)

        val outcome = engine(gateway, clock).execute(request)

        outcome.shouldBeInstanceOf<RetryOutcome.Succeeded>()
        gateway.lookups shouldContainExactly listOf(base)
        gateway.charges.map { it.idempotencyKey } shouldContainExactly listOf(base, base)
    }

    test("a lookup that itself reports a failure counts as no record") {
        val clock = MutableClock()
        val gateway = ScriptedGateway(timeout, approve)
        gateway.recorded[base] = timeout(base)

        engine(gateway, clock).execute(request).shouldBeInstanceOf<RetryOutcome.Succeeded>()
        gateway.charges.size shouldBe 2
    }

    test("a soft decline schedules a retry days out, which resumes under a fresh key") {
        val clock = MutableClock()
        val gateway = ScriptedGateway(decline(DeclineReason.InsufficientFunds), approve)
        val engine = engine(gateway, clock, policy = RetryPolicy())

        val scheduled = engine.execute(request).shouldBeInstanceOf<RetryOutcome.Scheduled>()
        scheduled.nextAttemptAt shouldBeGreaterThanOrEqualTo MutableClock.DEFAULT_START.plus(Duration.ofDays(1))
        scheduled.history.nextAttemptAt shouldBe scheduled.nextAttemptAt

        // A job that fires early changes nothing and calls nothing.
        clock.advance(Duration.ofHours(12))
        engine.execute(request, scheduled.history) shouldBe scheduled
        gateway.charges.size shouldBe 1

        clock.advance(Duration.ofDays(2))
        val resumed = engine.execute(request, scheduled.history).shouldBeInstanceOf<RetryOutcome.Succeeded>()
        resumed.result.idempotencyKey shouldBe IdempotencyKey("$base:retry-1")
        gateway.charges.map { it.idempotencyKey } shouldContainExactly listOf(base, IdempotencyKey("$base:retry-1"))
        gateway.charges[1] shouldBe request.copy(idempotencyKey = IdempotencyKey("$base:retry-1"))
    }

    test("a hard decline gives up, and the finished run can't be resumed") {
        val clock = MutableClock()
        val engine = engine(ScriptedGateway(decline(DeclineReason.StolenCard)), clock)

        val gaveUp = engine.execute(request).shouldBeInstanceOf<RetryOutcome.GaveUp>()
        gaveUp.reason shouldBe StopReason.HARD_DECLINE
        gaveUp.history.isFinished shouldBe true
        shouldThrow<IllegalStateException> { engine.execute(request, gaveUp.history) }
    }

    test("a resume after the window has closed gives up without calling the processor") {
        val clock = MutableClock()
        val gateway = ScriptedGateway(decline(DeclineReason.InsufficientFunds))
        val engine = engine(gateway, clock, policy = RetryPolicy(window = Duration.ofDays(3)))

        val scheduled = engine.execute(request).shouldBeInstanceOf<RetryOutcome.Scheduled>()
        clock.advance(Duration.ofDays(4)) // the billing job was down for days

        val gaveUp = engine.execute(request, scheduled.history).shouldBeInstanceOf<RetryOutcome.GaveUp>()
        gaveUp.reason shouldBe StopReason.WINDOW_EXHAUSTED
        gateway.charges.size shouldBe 1
    }

    test("a persistent outage gives up once the failure backoff is spent") {
        val clock = MutableClock()
        val sleeper = ClockSleeper(clock)
        val gateway = ScriptedGateway(unavailable, unavailable, unavailable, unavailable)

        val gaveUp = engine(gateway, clock, sleeper).execute(request).shouldBeInstanceOf<RetryOutcome.GaveUp>()

        gaveUp.reason shouldBe StopReason.RETRIES_EXHAUSTED
        gaveUp.result.shouldBeInstanceOf<ChargeResult.Failed>()
        sleeper.waits shouldContainExactly listOf(100L, 200L, 400L).map(Duration::ofMillis)
    }

    test("delays longer than maxInlineDelay are scheduled instead of slept") {
        val clock = MutableClock()
        val sleeper = ClockSleeper(clock)
        val slow = RetryPolicy(
            failureBackoff = ExponentialBackoff(Duration.ofMinutes(1), Duration.ofMinutes(5), 3, jitter = Jitter.NONE),
        )
        val engine = RetryEngine(
            ScriptedGateway(unavailable),
            slow,
            clock,
            sleeper,
            maxInlineDelay = Duration.ofSeconds(30),
        )

        val scheduled = engine.execute(request).shouldBeInstanceOf<RetryOutcome.Scheduled>()
        scheduled.nextAttemptAt shouldBe MutableClock.DEFAULT_START.plus(Duration.ofMinutes(1))
        sleeper.waits.shouldBeEmpty()
    }

    test("the same seed reproduces the same jittered waits") {
        fun waits(seed: Long): List<Duration> {
            val clock = MutableClock()
            val sleeper = ClockSleeper(clock)
            val jittered = RetryPolicy(
                failureBackoff = ExponentialBackoff(Duration.ofMillis(100), Duration.ofSeconds(1), 3),
            )
            engine(ScriptedGateway(unavailable, unavailable, approve), clock, sleeper, jittered, seed).execute(request)
            return sleeper.waits
        }
        waits(seed = 99) shouldBe waits(seed = 99)
    }

    test("rejects a history that belongs to another request") {
        val clock = MutableClock()
        val other = RetryHistory.start(IdempotencyKey("sub_synthetic_2:renewal:2026-12"))
        shouldThrow<IllegalArgumentException> { engine(ScriptedGateway(), clock).execute(request, other) }
    }

    context("against a mock processor") {
        fun requestWith(token: String) = request.copy(
            paymentMethod = TokenizedCard(token, CardBrand.VISA, "4242", CardExpiry(month = 12, year = 2028)),
        )

        test("timed out but charged: the lookup finds the charge and the card is charged exactly once") {
            val clock = MutableClock()
            val meridian = MockProcessors.meridian(sleeper = Sleeper.NONE)

            val outcome = engine(meridian, clock).execute(requestWith(MockTokens.TIMEOUT_AFTER_PROCESSING))

            outcome.shouldBeInstanceOf<RetryOutcome.Succeeded>()
            outcome.history.attempts.last().source shouldBe AttemptSource.LOOKUP
            meridian.calls shouldBe 1
            meridian.recordedCharges shouldBe 1
        }

        test("an ISO 8583 '51' is classified as insufficient funds and scheduled, a '43' gives up") {
            val clock = MutableClock()
            val meridian = MockProcessors.meridian(sleeper = Sleeper.NONE)
            val engine = engine(meridian, clock, policy = RetryPolicy())

            engine.execute(requestWith(MockTokens.decline("51"))).shouldBeInstanceOf<RetryOutcome.Scheduled>()
            val stolen = engine.execute(
                requestWith(MockTokens.decline("43")).copy(idempotencyKey = IdempotencyKey("sub_synthetic_9:renewal")),
            )
            stolen.shouldBeInstanceOf<RetryOutcome.GaveUp>().reason shouldBe StopReason.HARD_DECLINE
        }

        test("a processor that stays down is called once per allowed retry") {
            val clock = MutableClock()
            val tessera = MockProcessors.tessera(sleeper = Sleeper.NONE)

            val outcome = engine(tessera, clock).execute(requestWith(MockTokens.UNAVAILABLE))

            outcome.shouldBeInstanceOf<RetryOutcome.GaveUp>().reason shouldBe StopReason.RETRIES_EXHAUSTED
            tessera.calls shouldBe 4
            tessera.recordedCharges shouldBe 0
        }
    }
})
