package io.github.sidchi.payments.retry.scheduler

import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.DeclineReason
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.gateway.GatewayCapabilities
import io.github.sidchi.payments.gateway.PaymentGateway
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.github.sidchi.payments.idempotency.testing.SampleCharges
import io.github.sidchi.payments.retry.RetryEngine
import io.github.sidchi.payments.retry.RetryOutcome
import io.github.sidchi.payments.retry.RetryPolicy
import io.github.sidchi.payments.retry.ScriptedGateway
import io.github.sidchi.payments.retry.StopReason
import io.github.sidchi.payments.retry.approve
import io.github.sidchi.payments.retry.decline
import io.github.sidchi.payments.time.Sleeper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Duration
import java.time.temporal.ChronoUnit
import kotlin.random.Random

class RetrySchedulerSpec : FunSpec({
    val request = SampleCharges.request()
    val base = request.idempotencyKey
    val lease = Duration.ofMinutes(5)

    fun report(claimed: Int = 0, succeeded: Int = 0, lost: Int = 0, errored: Int = 0) =
        RunReport(claimed, succeeded, gaveUp = 0, rescheduled = 0, lost = lost, errored = errored)

    class Setup(gateway: PaymentGateway, batchSize: Int = 25, val errors: MutableList<Exception> = mutableListOf()) {
        val clock = MutableClock()
        val store = InMemoryRetryJobStore(clock)
        val engine = RetryEngine(gateway, RetryPolicy(), clock, Sleeper.NONE, random = Random(1))
        val scheduler = RetryScheduler(store, engine, lease, batchSize) { _, e -> errors += e }

        /** Runs the first attempt and parks the run, as a billing job would. */
        fun parkFirstAttempt(req: ChargeRequest = request): RetryOutcome.Scheduled {
            val outcome = engine.execute(req).shouldBeInstanceOf<RetryOutcome.Scheduled>()
            scheduler.schedule(req, outcome) shouldBe true
            return outcome
        }
    }

    test("a scheduled run is resumed once it is due and finishes the job") {
        val gateway = ScriptedGateway(decline(DeclineReason.InsufficientFunds), approve)
        val setup = Setup(gateway)
        val parked = setup.parkFirstAttempt()

        setup.scheduler.runDue() shouldBe report()
        setup.clock.advance(Duration.between(setup.clock.instant(), parked.nextAttemptAt))

        setup.scheduler.runDue() shouldBe report(claimed = 1, succeeded = 1)

        val job = checkNotNull(setup.store.find(base))
        job.state shouldBe RetryJobState.DONE
        job.history.stopReason shouldBe StopReason.APPROVED
        gateway.charges.map { it.idempotencyKey } shouldContainExactly listOf(base, IdempotencyKey("$base:retry-1"))
        setup.scheduler.runDue().claimed shouldBe 0
    }

    test("a run that needs yet another wait is parked again with its progress saved") {
        val gateway = ScriptedGateway(
            decline(DeclineReason.InsufficientFunds),
            decline(DeclineReason.InsufficientFunds),
            approve,
        )
        val setup = Setup(gateway)
        val first = setup.parkFirstAttempt()
        setup.clock.advance(Duration.between(setup.clock.instant(), first.nextAttemptAt))

        setup.scheduler.runDue().rescheduled shouldBe 1

        val job = checkNotNull(setup.store.find(base))
        job.state shouldBe RetryJobState.SCHEDULED
        job.history.attempts.size shouldBe 2
        // Stores keep microseconds; the history keeps the engine's nanosecond instant.
        job.runAt shouldBe checkNotNull(job.history.nextAttemptAt).truncatedTo(ChronoUnit.MICROS)
        (job.runAt > first.nextAttemptAt) shouldBe true

        // The frozen test clock must reach the engine's own instant, or the engine rightly says "not yet".
        setup.clock.advance(Duration.between(setup.clock.instant(), checkNotNull(job.history.nextAttemptAt)))
        setup.scheduler.runDue().succeeded shouldBe 1
    }

    test("a run the policy gives up on is finished, not retried") {
        val gateway = ScriptedGateway(decline(DeclineReason.InsufficientFunds), decline(DeclineReason.StolenCard))
        val setup = Setup(gateway)
        val parked = setup.parkFirstAttempt()
        setup.clock.advance(Duration.between(setup.clock.instant(), parked.nextAttemptAt))

        setup.scheduler.runDue().gaveUp shouldBe 1

        checkNotNull(setup.store.find(base)).history.stopReason shouldBe StopReason.HARD_DECLINE
    }

    test("a worker that crashed mid-run leaves the job to be taken over without a second charge") {
        val gateway = ScriptedGateway(decline(DeclineReason.InsufficientFunds), approve)
        val setup = Setup(gateway)
        val parked = setup.parkFirstAttempt()
        setup.clock.advance(Duration.between(setup.clock.instant(), parked.nextAttemptAt))

        // Worker A claims the job and dies before reporting anything.
        val crashed = setup.store.claimDue(1, lease).single()
        setup.scheduler.runDue().claimed shouldBe 0 // still leased to A

        setup.clock.advance(lease)
        setup.scheduler.runDue().succeeded shouldBe 1

        gateway.charges.size shouldBe 2 // the original attempt and exactly one retry
        shouldThrow<StaleClaimException> {
            setup.store.finish(crashed, checkNotNull(setup.store.find(base)).history)
        }
    }

    test("a worker superseded mid-run loses quietly and the newer claim's result stands") {
        val clock = MutableClock()
        val store = InMemoryRetryJobStore(clock)
        var thief: List<RetryClaim> = emptyList()
        val gateway = object : PaymentGateway {
            override val processorId = ProcessorId("scripted")
            override val capabilities = GatewayCapabilities.all()
            var calls = 0

            override fun charge(request: ChargeRequest): ChargeResult {
                calls++
                if (calls == 2) {
                    // The retry stalls past its lease and another worker claims the job meanwhile.
                    clock.advance(lease)
                    thief = store.claimDue(1, lease)
                }
                return if (calls == 1) {
                    decline(DeclineReason.InsufficientFunds)(request.idempotencyKey)
                } else {
                    approve(request.idempotencyKey)
                }
            }

            override fun lookup(idempotencyKey: IdempotencyKey): ChargeResult? = null
        }
        val engine = RetryEngine(gateway, RetryPolicy(), clock, Sleeper.NONE, random = Random(1))
        val scheduler = RetryScheduler(store, engine, lease)
        val parked = engine.execute(request).shouldBeInstanceOf<RetryOutcome.Scheduled>()
        scheduler.schedule(request, parked)
        clock.advance(Duration.between(clock.instant(), parked.nextAttemptAt))

        scheduler.runDue() shouldBe report(claimed = 1, lost = 1)

        thief.size shouldBe 1
        checkNotNull(store.find(base)).state shouldBe RetryJobState.SCHEDULED // the thief has not reported yet
    }

    test("a run that throws is reported, does not block the batch, and is retried after the lease") {
        val gateway = ScriptedGateway(decline(DeclineReason.InsufficientFunds))
        val setup = Setup(gateway)
        val parked = setup.parkFirstAttempt()
        setup.clock.advance(Duration.between(setup.clock.instant(), parked.nextAttemptAt))
        // The script is exhausted, so the engine's charge call throws IllegalStateException.

        setup.scheduler.runDue() shouldBe report(claimed = 1, errored = 1)

        setup.errors.map { it::class } shouldContainExactly listOf(IllegalStateException::class)
        checkNotNull(setup.store.find(base)).claims shouldBe 1
        setup.scheduler.runDue().claimed shouldBe 0
        setup.clock.advance(lease)
        setup.scheduler.runDue().claimed shouldBe 1
        checkNotNull(setup.store.find(base)).claims shouldBe 2
    }

    test("a pass claims at most one batch") {
        val gateway = ScriptedGateway(*Array(3) { decline(DeclineReason.InsufficientFunds) }, approve, approve, approve)
        val setup = Setup(gateway, batchSize = 2)
        val parked = (1..3).map { setup.parkFirstAttempt(SampleCharges.request("sub_$it:renewal")) }
        setup.clock.advance(Duration.between(setup.clock.instant(), parked.maxOf { it.nextAttemptAt }))

        setup.scheduler.runDue().claimed shouldBe 2
        setup.scheduler.runDue().claimed shouldBe 1
        setup.scheduler.runDue().claimed shouldBe 0
    }

    test("scheduling the same run twice is harmless") {
        val setup = Setup(ScriptedGateway(decline(DeclineReason.InsufficientFunds)))
        val parked = setup.parkFirstAttempt()
        setup.scheduler.schedule(request, parked) shouldBe false
        setup.scheduler.runDue().claimed shouldBe 0
        setup.errors.shouldBeEmpty()
    }
})
