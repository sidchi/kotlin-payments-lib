package io.github.sidchi.payments.retry

import io.github.sidchi.payments.domain.DeclineReason
import io.github.sidchi.payments.domain.FailureReason
import io.github.sidchi.payments.domain.RecoveryAction
import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Duration
import java.time.Instant
import kotlin.random.Random

class RetryPolicySpec : FunSpec({
    val t0: Instant = MutableClock.DEFAULT_START
    val noJitter =
        ExponentialBackoff(Duration.ofMillis(100), Duration.ofSeconds(1), maxRetries = 3, jitter = Jitter.NONE)
    val policy = RetryPolicy(
        failureBackoff = noJitter,
        rateLimitBackoff = noJitter.copy(initial = Duration.ofSeconds(1)),
    )

    fun decide(history: RetryHistory, p: RetryPolicy = policy, now: Instant = t0) = p.decide(history, now, Random(1))

    fun stop(reason: StopReason) = RetryDecision.Stop(reason)

    context("issuer answers") {
        test("an approval stops the run") {
            decide(runOf(approve)) shouldBe stop(StopReason.APPROVED)
        }

        test("every hard decline stops, whatever its recovery action") {
            val hard = DeclineReason.Hard::class.sealedSubclasses.mapNotNull { it.objectInstance }
            hard.shouldNotBeEmpty()
            hard.forEach { reason ->
                withClue(reason) { decide(runOf(decline(reason))) shouldBe stop(StopReason.HARD_DECLINE) }
            }
        }

        test("a soft decline that needs the customer is not retried automatically") {
            decide(runOf(decline(DeclineReason.AuthenticationRequired))) shouldBe
                stop(StopReason.AUTHENTICATION_REQUIRED)
        }

        test("insufficient funds follows the day-scale schedule, counted per reason") {
            val funds = decline(DeclineReason.InsufficientFunds)
            val expected = listOf(1L, 3L, 5L, 7L)
            expected.forEachIndexed { index, days ->
                val history = runOf(*Array(index + 1) { funds })
                val retry = decide(history).shouldBeInstanceOf<RetryDecision.Retry>()
                retry.category shouldBe RetryCategory.SOFT_DECLINE
                retry.delay shouldBeGreaterThanOrEqualTo Duration.ofDays(days)
                retry.delay shouldBeLessThanOrEqualTo Duration.ofDays(days).plusHours(2)
            }
            decide(runOf(funds, funds, funds, funds, funds)) shouldBe stop(StopReason.RETRIES_EXHAUSTED)
        }

        test("a different soft reason starts its own schedule") {
            val history = runOf(decline(DeclineReason.InsufficientFunds), decline(DeclineReason.DoNotHonor))
            val retry = decide(history).shouldBeInstanceOf<RetryDecision.Retry>()
            retry.delay shouldBeLessThanOrEqualTo Duration.ofDays(1).plusHours(2)
        }

        test("issuer outages back off in seconds, not days") {
            val retry = decide(runOf(decline(DeclineReason.IssuerUnavailable)))
                .shouldBeInstanceOf<RetryDecision.Retry>()
            retry.delay shouldBeLessThanOrEqualTo Duration.ofSeconds(5)
        }

        test("a soft reason without a rule is not retried") {
            val strict = RetryPolicy(softDeclineBackoff = emptyMap())
            decide(runOf(decline(DeclineReason.InsufficientFunds)), strict) shouldBe stop(StopReason.NO_RETRY_RULE)
        }

        test("rules for reasons that can't be retried automatically are rejected") {
            shouldThrow<IllegalArgumentException> {
                RetryPolicy(softDeclineBackoff = mapOf(DeclineReason.AuthenticationRequired to Backoff.NEVER))
            }
        }

        test("every default rule is for a RETRY_LATER reason") {
            RetryPolicy.DEFAULT_SOFT_DECLINE_BACKOFF.keys.forEach {
                it.recoveryAction shouldBe RecoveryAction.RETRY_LATER
            }
        }
    }

    context("failures") {
        test("an invalid request is never retried") {
            decide(runOf(fail(FailureReason.INVALID_REQUEST))) shouldBe stop(StopReason.INVALID_REQUEST)
        }

        test("each failure kind gets its category and backoff") {
            decide(runOf(unavailable)) shouldBe
                RetryDecision.Retry(Duration.ofMillis(100), RetryCategory.TRANSIENT_FAILURE)
            decide(runOf(timedOut)) shouldBe RetryDecision.Retry(Duration.ofMillis(100), RetryCategory.UNKNOWN_OUTCOME)
            decide(runOf(fail(FailureReason.NETWORK_ERROR))).shouldBeInstanceOf<RetryDecision.Retry>()
                .category shouldBe RetryCategory.UNKNOWN_OUTCOME
            decide(runOf(fail(FailureReason.RATE_LIMITED))) shouldBe
                RetryDecision.Retry(Duration.ofSeconds(1), RetryCategory.RATE_LIMITED)
        }

        test("consecutive failures walk the backoff until it runs out") {
            decide(runOf(unavailable, unavailable)) shouldBe
                RetryDecision.Retry(Duration.ofMillis(200), RetryCategory.TRANSIENT_FAILURE)
            decide(runOf(unavailable, timedOut, unavailable)) shouldBe
                RetryDecision.Retry(Duration.ofMillis(400), RetryCategory.TRANSIENT_FAILURE)
            decide(runOf(unavailable, unavailable, unavailable, unavailable)) shouldBe
                stop(StopReason.RETRIES_EXHAUSTED)
        }

        test("an issuer answer in between resets the failure backoff") {
            val history = runOf(unavailable, unavailable, decline(DeclineReason.ProcessingError), unavailable)
            decide(history) shouldBe RetryDecision.Retry(Duration.ofMillis(100), RetryCategory.TRANSIENT_FAILURE)
        }
    }

    context("run-wide budgets") {
        test("maxAttempts caps requests sent, whatever the backoff allows") {
            val capped = RetryPolicy(maxAttempts = 2, failureBackoff = noJitter)
            decide(runOf(unavailable), capped).shouldBeInstanceOf<RetryDecision.Retry>()
            decide(runOf(unavailable, unavailable), capped) shouldBe stop(StopReason.MAX_ATTEMPTS)
        }

        test("a retry that would start after the window closes is refused") {
            val history = runOf(decline(DeclineReason.InsufficientFunds), start = t0)
            val week = RetryPolicy(window = Duration.ofDays(7))
            val late = t0.plus(Duration.ofDays(6).plusHours(3))
            decide(history, week, now = late) shouldBe stop(StopReason.WINDOW_EXHAUSTED)
            decide(history, week, now = t0).shouldBeInstanceOf<RetryDecision.Retry>()
        }

        test("budgetExhausted catches a resume that comes too late or after too many attempts") {
            policy.budgetExhausted(runOf(), t0).shouldBeNull()
            val history = runOf(decline(DeclineReason.InsufficientFunds), start = t0)
            policy.budgetExhausted(history, t0.plus(Duration.ofDays(29))).shouldBeNull()
            policy.budgetExhausted(history, t0.plus(Duration.ofDays(31))) shouldBe StopReason.WINDOW_EXHAUSTED
            RetryPolicy(maxAttempts = 1).budgetExhausted(history, t0) shouldBe StopReason.MAX_ATTEMPTS
        }

        test("rejects invalid budgets") {
            shouldThrow<IllegalArgumentException> { RetryPolicy(maxAttempts = 0) }
            shouldThrow<IllegalArgumentException> { RetryPolicy(window = Duration.ofDays(-1)) }
        }

        test("cannot decide on an empty run") {
            shouldThrow<IllegalArgumentException> { decide(runOf()) }
        }
    }
})
