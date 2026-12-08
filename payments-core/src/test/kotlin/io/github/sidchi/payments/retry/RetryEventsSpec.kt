package io.github.sidchi.payments.retry

import io.github.sidchi.payments.domain.DeclineReason
import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.github.sidchi.payments.idempotency.testing.SampleCharges
import io.github.sidchi.payments.observability.PaymentEvent
import io.github.sidchi.payments.observability.PaymentObserver
import io.github.sidchi.payments.observability.RecordingObserver
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Duration
import kotlin.random.Random

class RetryEventsSpec : FunSpec({
    val request = SampleCharges.request()
    val fastFailures = RetryPolicy(
        failureBackoff = ExponentialBackoff(Duration.ofMillis(100), Duration.ofSeconds(1), 3, jitter = Jitter.NONE),
    )

    fun engine(gateway: ScriptedGateway, clock: MutableClock, observer: PaymentObserver) =
        RetryEngine(gateway, fastFailures, clock, ClockSleeper(clock), random = Random(1), observer = observer)

    test("every attempt is reported with its decision, then the outcome") {
        val recorder = RecordingObserver()

        val outcome = engine(ScriptedGateway(unavailable, approve), MutableClock(), recorder).execute(request)

        val attempts = recorder.eventsOf<PaymentEvent.RetryAttempted>()
        attempts.map { it.attempt } shouldContainExactly outcome.history.attempts
        attempts.map { it.decision } shouldContainExactly listOf(
            RetryDecision.Retry(Duration.ofMillis(100), RetryCategory.TRANSIENT_FAILURE),
            RetryDecision.Stop(StopReason.APPROVED),
        )
        attempts.map { it.baseKey }.toSet() shouldBe setOf(request.idempotencyKey)
        recorder.events.last() shouldBe PaymentEvent.RetryExecuted(outcome)
    }

    test("a resumed run that isn't due yet reports only its outcome") {
        val clock = MutableClock()
        val first = engine(ScriptedGateway(decline(DeclineReason.InsufficientFunds)), clock, PaymentObserver.NONE)
            .execute(request)
        first.shouldBeInstanceOf<RetryOutcome.Scheduled>()
        val recorder = RecordingObserver()

        val early = engine(ScriptedGateway(), clock, recorder).execute(request, first.history)

        early.shouldBeInstanceOf<RetryOutcome.Scheduled>()
        recorder.events shouldContainExactly listOf(PaymentEvent.RetryExecuted(early))
    }

    test("a failing observer doesn't change the run") {
        val broken = PaymentObserver { error("log appender down") }

        val outcome = engine(ScriptedGateway(unavailable, approve), MutableClock(), broken).execute(request)

        outcome.shouldBeInstanceOf<RetryOutcome.Succeeded>()
        outcome.history.attempts.size shouldBe 2
    }
})
