package io.github.sidchi.payments.retry

import io.github.sidchi.payments.domain.DeclineReason
import io.github.sidchi.payments.gateway.PaymentGateway
import io.github.sidchi.payments.gateway.asSuspending
import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.github.sidchi.payments.idempotency.testing.SampleCharges
import io.github.sidchi.payments.observability.PaymentEvent
import io.github.sidchi.payments.observability.PaymentObserver
import io.github.sidchi.payments.observability.RecordingObserver
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import java.time.Duration
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class SuspendRetryEngineSpec : FunSpec({
    val request = SampleCharges.request()
    val base = request.idempotencyKey
    val fastFailures = RetryPolicy(
        failureBackoff = ExponentialBackoff(Duration.ofMillis(100), Duration.ofSeconds(1), 3, jitter = Jitter.NONE),
    )

    fun TestScope.engine(
        gateway: PaymentGateway,
        policy: RetryPolicy = fastFailures,
        clock: MutableClock = MutableClock(),
        observer: PaymentObserver = PaymentObserver.NONE,
        seed: Long = 1,
    ) = SuspendRetryEngine(
        gateway.asSuspending(StandardTestDispatcher(testScheduler)),
        policy,
        clock,
        random = Random(seed),
        observer = observer,
    )

    test("in-process backoff is a delay, so it runs on virtual time") {
        runTest {
            val gateway = ScriptedGateway(unavailable, unavailable, approve)

            val outcome = engine(gateway).execute(request)

            outcome.shouldBeInstanceOf<RetryOutcome.Succeeded>()
            gateway.charges.map { it.idempotencyKey } shouldContainExactly listOf(base, base, base)
            currentTime shouldBe 300L // 100 ms + 200 ms of backoff, none of it real
        }
    }

    test("it runs the same loop as the blocking engine") {
        // Full jitter, a timeout that must be looked up, and a resend: the paths where the engines could drift apart.
        val policy = RetryPolicy()
        val script = arrayOf(unavailable, timedOut, approve)

        val blockingClock = MutableClock()
        val blockingEvents = RecordingObserver()
        val blocking = RetryEngine(
            ScriptedGateway(*script),
            policy,
            blockingClock,
            ClockSleeper(blockingClock),
            random = Random(7),
            observer = blockingEvents,
        ).execute(request)

        val suspendingEvents = RecordingObserver()
        val suspending = runTestReturning {
            engine(ScriptedGateway(*script), policy, observer = suspendingEvents, seed = 7).execute(request)
        }

        fun RetryOutcome.path() = history.attempts.map { Triple(it.idempotencyKey, it.result, it.source) }
        suspending.path() shouldBe blocking.path()
        suspending.history.stopReason shouldBe blocking.history.stopReason
        suspendingEvents.eventsOf<PaymentEvent.RetryAttempted>().map { it.decision } shouldBe
            blockingEvents.eventsOf<PaymentEvent.RetryAttempted>().map { it.decision }
    }

    test("a backoff longer than maxInlineDelay is scheduled, not waited out") {
        runTest {
            val outcome = engine(ScriptedGateway(decline(DeclineReason.InsufficientFunds))).execute(request)

            outcome.shouldBeInstanceOf<RetryOutcome.Scheduled>()
            currentTime shouldBe 0L
        }
    }

    test("cancelling during backoff stops the run before the next attempt") {
        runTest {
            val gateway = ScriptedGateway(unavailable, approve)
            val engine = engine(gateway)

            val run = launch { engine.execute(request) }
            advanceTimeBy(50.milliseconds) // first attempt done, 100 ms backoff in progress
            run.cancel()
            advanceUntilIdle()

            run.isCancelled shouldBe true
            gateway.charges.size shouldBe 1
        }
    }
})

/** Runs [block] under [runTest] and hands back its value. */
private fun <T> runTestReturning(block: suspend TestScope.() -> T): T {
    var result: Result<T>? = null
    runTest { result = runCatching { block() } }
    return checkNotNull(result).getOrThrow()
}
