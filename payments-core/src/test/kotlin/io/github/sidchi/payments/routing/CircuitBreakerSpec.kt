package io.github.sidchi.payments.routing

import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.DeclineReason
import io.github.sidchi.payments.domain.FailureReason
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.github.sidchi.payments.retry.approve
import io.github.sidchi.payments.retry.decline
import io.github.sidchi.payments.retry.fail
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CircuitBreakerSpec : FunSpec({
    val id = ProcessorId("meridian-us")
    val openFor = Duration.ofSeconds(30)
    val config = CircuitBreakerConfig(
        failureRateThreshold = 0.5,
        slidingWindowSize = 4,
        minimumCalls = 4,
        openDuration = openFor,
        halfOpenTrialCalls = 2,
    )

    fun breaker(
        clock: MutableClock = MutableClock(),
        listener: CircuitBreakerListener = CircuitBreakerListener.NONE,
    ) = CircuitBreaker(id, config, clock, listener)

    fun CircuitBreaker.call(signal: HealthSignal) = record(checkNotNull(tryAcquire()) { "permit refused" }, signal)

    fun CircuitBreaker.calls(vararg signals: HealthSignal) = signals.forEach { call(it) }

    val ok = HealthSignal.SUCCESS
    val bad = HealthSignal.FAILURE

    test("stays closed until the window holds minimumCalls, even if every call failed") {
        val breaker = breaker()
        breaker.calls(bad, bad, bad)
        breaker.state shouldBe CircuitState.CLOSED
        breaker.call(bad)
        breaker.state shouldBe CircuitState.OPEN
    }

    test("opens when the failure rate reaches the threshold and then refuses calls") {
        val breaker = breaker()
        breaker.calls(ok, bad, ok, bad)

        breaker.state shouldBe CircuitState.OPEN
        breaker.tryAcquire().shouldBeNull()
        breaker.snapshot().probeAt shouldBe MutableClock.DEFAULT_START.plus(openFor)
    }

    test("the sliding window forgets old outcomes") {
        val breaker = breaker()
        breaker.calls(bad, ok, ok, ok) // 25%
        breaker.calls(ok) // evicts the failure: 0 of 4
        breaker.snapshot().failedCalls shouldBe 0
        breaker.calls(bad) // 1 of 4
        breaker.state shouldBe CircuitState.CLOSED
        breaker.snapshot().failureRate shouldBe 0.25
    }

    test("ignored signals don't count toward the window") {
        val breaker = breaker()
        repeat(10) { breaker.call(HealthSignal.IGNORED) }
        breaker.snapshot().bufferedCalls shouldBe 0
        breaker.snapshot().failureRate.shouldBeNull()
    }

    test("after the open period exactly halfOpenTrialCalls probes are let through") {
        val clock = MutableClock()
        val breaker = breaker(clock)
        breaker.calls(bad, bad, bad, bad)

        clock.advance(openFor.minusMillis(1))
        breaker.tryAcquire().shouldBeNull()
        clock.advance(Duration.ofMillis(1))

        breaker.state shouldBe CircuitState.HALF_OPEN
        val probes = List(3) { breaker.tryAcquire() }
        probes.count { it != null } shouldBe 2
    }

    test("half-open closes once every probe succeeds") {
        val clock = MutableClock()
        val breaker = breaker(clock)
        breaker.calls(bad, bad, bad, bad)
        clock.advance(openFor)

        breaker.calls(ok)
        breaker.state shouldBe CircuitState.HALF_OPEN
        breaker.calls(ok)
        breaker.state shouldBe CircuitState.CLOSED
        breaker.snapshot().bufferedCalls shouldBe 0
    }

    test("a failed probe re-opens the breaker for a fresh open period") {
        val clock = MutableClock()
        val breaker = breaker(clock)
        breaker.calls(bad, bad, bad, bad)
        clock.advance(openFor)

        breaker.calls(ok, bad)

        breaker.state shouldBe CircuitState.OPEN
        breaker.snapshot().probeAt shouldBe clock.instant().plus(openFor)
    }

    test("an ignored probe frees its slot for another call") {
        val clock = MutableClock()
        val breaker = breaker(clock)
        breaker.calls(bad, bad, bad, bad)
        clock.advance(openFor)

        val first = breaker.tryAcquire().shouldNotBeNull()
        breaker.tryAcquire().shouldNotBeNull()
        breaker.tryAcquire().shouldBeNull()

        breaker.record(first, HealthSignal.IGNORED)
        breaker.tryAcquire().shouldNotBeNull()
    }

    test("an outcome from a permit issued before a state change is discarded") {
        val clock = MutableClock()
        val breaker = breaker(clock)
        val slow = breaker.tryAcquire().shouldNotBeNull() // issued while closed
        breaker.calls(bad, bad, bad, bad)
        clock.advance(openFor)
        breaker.state shouldBe CircuitState.HALF_OPEN

        breaker.record(slow, ok) // must not count as a probe
        breaker.state shouldBe CircuitState.HALF_OPEN
        breaker.record(slow, bad) // nor fail one
        breaker.state shouldBe CircuitState.HALF_OPEN
    }

    test("reset closes an open breaker") {
        val breaker = breaker()
        breaker.calls(bad, bad, bad, bad)
        breaker.reset()
        breaker.state shouldBe CircuitState.CLOSED
        breaker.tryAcquire().shouldNotBeNull()
    }

    test("listeners see every transition in order") {
        val clock = MutableClock()
        val seen = mutableListOf<Pair<CircuitState, CircuitState>>()
        val breaker = breaker(clock) { seen += it.from to it.to }

        breaker.calls(bad, bad, bad, bad)
        clock.advance(openFor)
        breaker.calls(bad)
        clock.advance(openFor)
        breaker.calls(ok, ok)

        seen shouldContainExactly listOf(
            CircuitState.CLOSED to CircuitState.OPEN,
            CircuitState.OPEN to CircuitState.HALF_OPEN,
            CircuitState.HALF_OPEN to CircuitState.OPEN,
            CircuitState.OPEN to CircuitState.HALF_OPEN,
            CircuitState.HALF_OPEN to CircuitState.CLOSED,
        )
    }

    test("concurrent callers never get more half-open probes than configured") {
        val clock = MutableClock()
        val breaker = CircuitBreaker(id, config.copy(halfOpenTrialCalls = 3), clock)
        breaker.calls(bad, bad, bad, bad)
        clock.advance(openFor)

        val threads = 16
        val granted = AtomicInteger()
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(threads) {
                pool.execute {
                    start.await()
                    repeat(100) { if (breaker.tryAcquire() != null) granted.incrementAndGet() }
                }
            }
            start.countDown()
        } finally {
            pool.shutdown()
            pool.awaitTermination(10, TimeUnit.SECONDS) shouldBe true
        }
        granted.get() shouldBe 3
    }

    test("concurrent failures trip the breaker exactly once") {
        val transitions = AtomicInteger()
        val breaker = CircuitBreaker(id, config, MutableClock()) { transitions.incrementAndGet() }
        val pool = Executors.newFixedThreadPool(8)
        try {
            repeat(8) {
                pool.execute { repeat(200) { breaker.tryAcquire()?.let { breaker.record(it, bad) } } }
            }
        } finally {
            pool.shutdown()
            pool.awaitTermination(10, TimeUnit.SECONDS) shouldBe true
        }
        breaker.state shouldBe CircuitState.OPEN
        transitions.get() shouldBe 1
    }

    context("config validation") {
        val invalid: Map<String, () -> CircuitBreakerConfig> = mapOf(
            "zero threshold" to { CircuitBreakerConfig(failureRateThreshold = 0.0) },
            "threshold above 1" to { CircuitBreakerConfig(failureRateThreshold = 1.5) },
            "empty window" to { CircuitBreakerConfig(slidingWindowSize = 0, minimumCalls = 0) },
            "minimum above window" to { CircuitBreakerConfig(slidingWindowSize = 5, minimumCalls = 6) },
            "zero open duration" to { CircuitBreakerConfig(openDuration = Duration.ZERO) },
            "no trial calls" to { CircuitBreakerConfig(halfOpenTrialCalls = 0) },
        )
        invalid.forEach { (name, build) ->
            test("rejects $name") { shouldThrow<IllegalArgumentException> { build() } }
        }
    }

    context("health signals") {
        val key = IdempotencyKey("sub_synthetic_1:renewal:2026-12")
        val cases: List<Triple<String, ChargeResult, HealthSignal>> = listOf(
            Triple("approved", approve(key), HealthSignal.SUCCESS),
            Triple("insufficient funds", decline(DeclineReason.InsufficientFunds)(key), HealthSignal.SUCCESS),
            Triple("stolen card", decline(DeclineReason.StolenCard)(key), HealthSignal.SUCCESS),
            Triple("503", fail(FailureReason.PROCESSOR_UNAVAILABLE)(key), HealthSignal.FAILURE),
            Triple("429", fail(FailureReason.RATE_LIMITED)(key), HealthSignal.FAILURE),
            Triple("timeout", fail(FailureReason.TIMEOUT)(key), HealthSignal.FAILURE),
            Triple("network error", fail(FailureReason.NETWORK_ERROR)(key), HealthSignal.FAILURE),
            Triple("invalid request", fail(FailureReason.INVALID_REQUEST)(key), HealthSignal.IGNORED),
        )
        cases.forEach { (name, result, expected) ->
            test("$name is $expected") { HealthSignal.of(result) shouldBe expected }
        }
    }
})
