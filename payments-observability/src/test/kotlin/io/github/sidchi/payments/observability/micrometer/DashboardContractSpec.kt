package io.github.sidchi.payments.observability.micrometer

import io.github.sidchi.payments.idempotency.testing.SampleCharges
import io.github.sidchi.payments.observability.GatewayOperation
import io.github.sidchi.payments.observability.PaymentEvent
import io.github.sidchi.payments.observability.PaymentObserver
import io.github.sidchi.payments.observability.Samples
import io.github.sidchi.payments.observability.ScriptGateway
import io.github.sidchi.payments.observability.asCircuitBreakerListener
import io.github.sidchi.payments.observability.observed
import io.github.sidchi.payments.retry.RetryEngine
import io.github.sidchi.payments.routing.CircuitBreakerConfig
import io.github.sidchi.payments.routing.CircuitBreakerRegistry
import io.github.sidchi.payments.routing.ProcessorRouter
import io.github.sidchi.payments.time.Sleeper
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.io.File
import java.time.Duration
import kotlin.random.Random

/**
 * Keeps `observability/grafana/payments-dashboard.json` honest: every Prometheus series it queries must come from a
 * meter this observer registers, so renaming a meter without updating the dashboard fails the build.
 */
class DashboardContractSpec : FunSpec({
    val prometheusSuffixes = Regex("(_seconds)?(_bucket|_count|_sum|_total)?$")

    test("every metric in the sample dashboard is emitted by MicrometerPaymentObserver") {
        val dashboard = File(checkNotNull(System.getProperty("payments.dashboard")) { "payments.dashboard not set" })
        val registry = SimpleMeterRegistry()
        val metrics = MicrometerPaymentObserver(registry)
        exerciseEveryMeter(metrics)

        val queried = Regex("""\bpayments_[a-z_]+""").findAll(dashboard.readText()).map { it.value }.toSet()
        val emitted = registry.meters.map { it.id.name }.toSet()
        val missing = queried.filter { series -> series.replace(prometheusSuffixes, "").replace('_', '.') !in emitted }

        queried.shouldNotBeEmpty()
        missing.shouldBeEmpty()
    }
})

/** Drives a retry run through a router with a tripping breaker, so every meter type is registered at least once. */
private fun exerciseEveryMeter(metrics: PaymentObserver) {
    val router = ProcessorRouter(
        listOf(
            ScriptGateway(Samples.meridian, Samples.unavailable).observed(metrics),
            ScriptGateway(Samples.tessera, Samples.unavailable, Samples.approve).observed(metrics),
        ),
        breakers = CircuitBreakerRegistry(
            defaultConfig = Samples.tripOnFirstFailure,
            overrides = mapOf(Samples.tessera to CircuitBreakerConfig()), // only meridian trips
            listener = metrics.asCircuitBreakerListener(),
        ),
        observer = metrics,
    )
    // Attempt 1: meridian fails and trips, tessera fails too, so the run backs off. Attempt 2: meridian is skipped
    // (circuit open) and tessera approves.
    RetryEngine(router, Samples.fastFailures, sleeper = Sleeper.NONE, random = Random(1), observer = metrics)
        .execute(SampleCharges.request())

    val key = SampleCharges.request().idempotencyKey
    metrics.onEvent(PaymentEvent.GatewayCall(Samples.meridian, GatewayOperation.LOOKUP, key, null, Duration.ZERO))
}
