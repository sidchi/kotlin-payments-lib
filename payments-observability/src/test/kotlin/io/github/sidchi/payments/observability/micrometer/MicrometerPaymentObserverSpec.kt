package io.github.sidchi.payments.observability.micrometer

import io.github.sidchi.payments.idempotency.testing.SampleCharges
import io.github.sidchi.payments.observability.GatewayOperation
import io.github.sidchi.payments.observability.PaymentEvent
import io.github.sidchi.payments.observability.Samples
import io.github.sidchi.payments.observability.ScriptGateway
import io.github.sidchi.payments.observability.asCircuitBreakerListener
import io.github.sidchi.payments.retry.RetryEngine
import io.github.sidchi.payments.retry.RetryOutcome
import io.github.sidchi.payments.routing.CircuitBreakerRegistry
import io.github.sidchi.payments.routing.ProcessorRouter
import io.github.sidchi.payments.time.Sleeper
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.random.Random

class MicrometerPaymentObserverSpec : FunSpec({
    val request = SampleCharges.request()
    val key = request.idempotencyKey

    test("gateway calls are timed by processor, operation, outcome and reason") {
        val registry = SimpleMeterRegistry()
        val metrics = MicrometerPaymentObserver(registry)

        metrics.onEvent(
            PaymentEvent.GatewayCall(
                Samples.meridian,
                GatewayOperation.CHARGE,
                key,
                Samples.insufficientFunds(key),
                Duration.ofMillis(180),
            ),
        )
        metrics.onEvent(
            PaymentEvent.GatewayCall(Samples.meridian, GatewayOperation.LOOKUP, key, null, Duration.ofMillis(20)),
        )

        val declines = registry.get("payments.gateway.calls")
            .tags("processor", "meridian-us", "operation", "charge", "outcome", "declined")
            .tag("reason", "insufficient_funds")
            .timer()
        declines.count() shouldBe 1L
        declines.totalTime(TimeUnit.MILLISECONDS) shouldBe 180.0
        registry.get("payments.gateway.calls").tags("operation", "lookup", "outcome", "not_found", "reason", "none")
            .timer().count() shouldBe 1L
    }

    test("a retry run records each attempt, its backoff, and how the run ended") {
        val registry = SimpleMeterRegistry()
        val engine = RetryEngine(
            ScriptGateway(Samples.meridian, Samples.unavailable, Samples.approve),
            Samples.fastFailures,
            sleeper = Sleeper.NONE,
            random = Random(1),
            observer = MicrometerPaymentObserver(registry),
        )

        engine.execute(request).shouldBeInstanceOf<RetryOutcome.Succeeded>()

        registry.get("payments.retry.attempts")
            .tags("decision", "retry", "category", "transient_failure", "outcome", "failed", "source", "charge")
            .counter().count() shouldBe 1.0
        registry.get("payments.retry.attempts").tags("decision", "stop", "category", "none", "outcome", "approved")
            .counter().count() shouldBe 1.0
        registry.get("payments.retry.backoff").tag("category", "transient_failure").timer()
            .totalTime(TimeUnit.MILLISECONDS) shouldBe 100.0
        registry.get("payments.retry.runs").tags("result", "succeeded", "stop_reason", "approved")
            .counter().count() shouldBe 1.0
        val attempts = registry.get("payments.retry.run.attempts").tag("result", "succeeded").summary()
        attempts.count() shouldBe 1L
        attempts.totalAmount() shouldBe 2.0
    }

    test("a scheduled run counts as scheduled and records no attempts-per-run sample") {
        val registry = SimpleMeterRegistry()
        val engine = RetryEngine(
            ScriptGateway(Samples.meridian, Samples.insufficientFunds),
            sleeper = Sleeper.NONE,
            observer = MicrometerPaymentObserver(registry),
        )

        engine.execute(request).shouldBeInstanceOf<RetryOutcome.Scheduled>()

        registry.get("payments.retry.runs").tags("result", "scheduled", "stop_reason", "none")
            .counter().count() shouldBe 1.0
        registry.find("payments.retry.run.attempts").summary().shouldBeNull()
    }

    test("routing records cascades, skips, breaker transitions and breaker state") {
        val registry = SimpleMeterRegistry()
        val metrics = MicrometerPaymentObserver(registry)
        val router = ProcessorRouter(
            listOf(
                ScriptGateway(Samples.meridian, Samples.unavailable),
                ScriptGateway(Samples.tessera, Samples.approve),
            ),
            breakers = CircuitBreakerRegistry(
                defaultConfig = Samples.tripOnFirstFailure,
                listener = metrics.asCircuitBreakerListener(),
            ),
            observer = metrics,
        )

        router.route(request) // meridian fails and trips its breaker; tessera approves
        router.route(SampleCharges.request(key = "sub_synthetic_2:renewal:2026-12")) // meridian skipped

        registry.get("payments.router.routes").tags("processor", "tessera-eu", "outcome", "approved")
            .tag("cascaded", "true").counter().count() shouldBe 1.0
        registry.get("payments.router.routes").tags("processor", "tessera-eu", "cascaded", "false")
            .counter().count() shouldBe 1.0
        registry.get("payments.router.skips").tags("processor", "meridian-us", "reason", "circuit_open")
            .counter().count() shouldBe 1.0
        registry.get("payments.circuit.transitions").tags("processor", "meridian-us", "from", "closed", "to", "open")
            .counter().count() shouldBe 1.0
        registry.get("payments.circuit.state").tag("processor", "meridian-us").gauge().value() shouldBe 2.0
    }

    test("meter names take the configured prefix") {
        val registry = SimpleMeterRegistry()
        val metrics = MicrometerPaymentObserver(registry, prefix = "billing", latencyHistograms = false)

        val approved = Samples.approve(key)
        val call = PaymentEvent.GatewayCall(Samples.tessera, GatewayOperation.CHARGE, key, approved, Duration.ZERO)

        metrics.onEvent(call)

        registry.find("billing.gateway.calls").timer().shouldNotBeNull()
        registry.find("payments.gateway.calls").timer().shouldBeNull()
    }
})
