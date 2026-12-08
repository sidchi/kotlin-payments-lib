package io.github.sidchi.payments.observability

import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.routing.CircuitState
import io.github.sidchi.payments.routing.CircuitTransition
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.time.Instant

class PaymentObserverSpec : FunSpec({
    val transition = CircuitTransition(
        ProcessorId("meridian-us"),
        CircuitState.CLOSED,
        CircuitState.OPEN,
        Instant.parse("2026-12-08T12:00:00Z"),
    )
    val event = PaymentEvent.CircuitTransitioned(transition)

    test("of() forwards every event to each observer in order") {
        val seen = mutableListOf<String>()
        val combined = PaymentObserver.of(
            PaymentObserver { seen += "first" },
            PaymentObserver { seen += "second" },
        )

        combined.onEvent(event)

        seen shouldContainExactly listOf("first", "second")
    }

    test("a throwing observer doesn't starve the ones after it") {
        val recorder = RecordingObserver()
        val combined = PaymentObserver.of(PaymentObserver { error("metrics backend down") }, recorder)

        combined.onEvent(event)

        recorder.events shouldContainExactly listOf(event)
    }

    test("of() drops NONE and unwraps a single observer") {
        val recorder = RecordingObserver()

        PaymentObserver.of() shouldBeSameInstanceAs PaymentObserver.NONE
        PaymentObserver.of(PaymentObserver.NONE, recorder) shouldBeSameInstanceAs recorder
    }

    test("the circuit-breaker adapter reports transitions as events") {
        val recorder = RecordingObserver()

        recorder.asCircuitBreakerListener().onTransition(transition)

        recorder.events shouldContainExactly listOf(event)
    }

    test("the circuit-breaker adapter swallows observer failures") {
        val listener = PaymentObserver { error("boom") }.asCircuitBreakerListener()

        listener.onTransition(transition) shouldBe Unit
    }
})
