package io.github.sidchi.payments.routing

import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.idempotency.testing.SampleCharges
import io.github.sidchi.payments.observability.PaymentEvent
import io.github.sidchi.payments.observability.RecordingObserver
import io.github.sidchi.payments.observability.asCircuitBreakerListener
import io.github.sidchi.payments.retry.approve
import io.github.sidchi.payments.retry.unavailable
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe

class RouterEventsSpec : FunSpec({
    val request = SampleCharges.request()

    test("every routed charge is reported with its path") {
        val recorder = RecordingObserver()
        val router = ProcessorRouter(
            listOf(ScriptedProcessor("meridian-us", unavailable), ScriptedProcessor("tessera-eu", approve)),
            observer = recorder,
        )

        val outcome = router.route(request)

        recorder.events shouldContainExactly listOf(PaymentEvent.Routed(outcome))
        outcome.cascaded shouldBe true
    }

    test("breaker transitions arrive as events through the listener adapter") {
        val recorder = RecordingObserver()
        val breakers = CircuitBreakerRegistry(
            defaultConfig = tripAfter(1),
            listener = recorder.asCircuitBreakerListener(),
        )
        val router = ProcessorRouter(
            listOf(ScriptedProcessor("meridian-us", unavailable), ScriptedProcessor("tessera-eu", approve)),
            breakers = breakers,
            observer = recorder,
        )

        router.route(request)

        val transitions = recorder.eventsOf<PaymentEvent.CircuitTransitioned>().map { it.transition }
        transitions.map { Triple(it.processorId, it.from, it.to) } shouldContainExactly listOf(
            Triple(ProcessorId("meridian-us"), CircuitState.CLOSED, CircuitState.OPEN),
        )
    }
})
