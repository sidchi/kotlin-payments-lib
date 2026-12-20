package io.github.sidchi.payments.retry.scheduler.testing

import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.github.sidchi.payments.retry.scheduler.RetryJob
import io.github.sidchi.payments.retry.scheduler.RetryJobState
import io.github.sidchi.payments.retry.scheduler.RetryJobStore
import io.github.sidchi.payments.retry.scheduler.StaleClaimException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.factory.TestFactory
import io.kotest.core.spec.style.funSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Duration
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Behaviour every [RetryJobStore] must have. Include it from a spec with a factory that returns an **empty** store
 * driven by the given clock:
 *
 * ```kotlin
 * class MyStoreSpec : FunSpec({ include(retryJobStoreContract { clock -> MyStore(clock) }) })
 * ```
 */
public fun retryJobStoreContract(newStore: (MutableClock) -> RetryJobStore): TestFactory = funSpec {
    val lease = Duration.ofMinutes(5)
    val key = "sub_synthetic_1:renewal:2026-12"
    val id = IdempotencyKey(key)

    /** A store with one job for [key] due [due] after the clock's start. */
    fun seeded(due: Duration = Duration.ofHours(1), name: String = key): Pair<MutableClock, RetryJobStore> {
        val clock = MutableClock()
        val store = newStore(clock)
        val runAt = clock.instant().plus(due)
        store.enqueue(SampleRetryJobs.request(name), SampleRetryJobs.parkedHistory(name, runAt), runAt) shouldBe true
        return clock to store
    }

    test("an enqueued job round-trips its request and history exactly") {
        val clock = MutableClock()
        val store = newStore(clock)
        val runAt = clock.instant().plus(Duration.ofDays(3))
        val request = SampleRetryJobs.request(key)
        val history = SampleRetryJobs.parkedHistory(key, runAt)

        store.enqueue(request, history, runAt) shouldBe true

        val job = store.find(id).shouldBeInstanceOf<RetryJob>()
        job.request shouldBe request
        job.history shouldBe history
        job.state shouldBe RetryJobState.SCHEDULED
        job.runAt shouldBe runAt
        job.fence shouldBe 0
        job.claims shouldBe 0
    }

    test("wallet requests and finished histories round-trip too") {
        val clock = MutableClock()
        val store = newStore(clock)
        val runAt = clock.instant().plusSeconds(1)
        val request = SampleRetryJobs.walletRequest(key)
        store.enqueue(request, SampleRetryJobs.parkedHistory(key, runAt), runAt)
        clock.advance(Duration.ofSeconds(2))
        val claim = store.claimDue(1, lease).single()
        val done = SampleRetryJobs.approvedHistory(key, runAt)

        store.finish(claim, done)

        val job = checkNotNull(store.find(id))
        job.request shouldBe request
        job.history shouldBe done
        job.state shouldBe RetryJobState.DONE
    }

    test("enqueue is idempotent per key and leaves the first job untouched") {
        val (clock, store) = seeded()
        val later = clock.instant().plus(Duration.ofDays(9))

        store.enqueue(SampleRetryJobs.request(key), SampleRetryJobs.parkedHistory(key, later), later) shouldBe false

        checkNotNull(store.find(id)).runAt shouldBe clock.instant().plus(Duration.ofHours(1))
    }

    test("enqueue rejects a history for another key or a run that already stopped") {
        val clock = MutableClock()
        val store = newStore(clock)
        val runAt = clock.instant().plusSeconds(1)

        shouldThrow<IllegalArgumentException> {
            store.enqueue(SampleRetryJobs.request(key), SampleRetryJobs.parkedHistory("other", runAt), runAt)
        }
        shouldThrow<IllegalArgumentException> {
            store.enqueue(SampleRetryJobs.request(key), SampleRetryJobs.approvedHistory(key, runAt), runAt)
        }
        store.find(id).shouldBeNull()
    }

    test("a job is not claimable before its run time, and is claimable at it") {
        val (clock, store) = seeded(due = Duration.ofHours(1))
        store.claimDue(10, lease).shouldBeEmpty()

        clock.advance(Duration.ofHours(1).minusSeconds(1))
        store.claimDue(10, lease).shouldBeEmpty()

        clock.advance(Duration.ofSeconds(1))
        val claim = store.claimDue(10, lease).single()
        claim.job.id shouldBe id
        claim.fence shouldBe 1
        claim.job.claims shouldBe 1
        claim.leaseExpiresAt shouldBe clock.instant().plus(lease)
    }

    test("a claimed job is invisible to other workers until its lease expires, then it is taken over") {
        val (clock, store) = seeded(due = Duration.ZERO)
        val first = store.claimDue(10, lease).single()

        store.claimDue(10, lease).shouldBeEmpty()
        clock.advance(lease.minusSeconds(1))
        store.claimDue(10, lease).shouldBeEmpty()

        clock.advance(Duration.ofSeconds(1))
        val second = store.claimDue(10, lease).single()
        second.fence shouldBe first.fence + 1
        second.job.claims shouldBe 2
        // The takeover resumes from what was persisted, not from the crashed worker's memory.
        second.job.history shouldBe first.job.history
    }

    test("a superseded claim can neither reschedule, finish nor extend") {
        val (clock, store) = seeded(due = Duration.ZERO)
        val stale = store.claimDue(10, lease).single()
        clock.advance(lease)
        val current = store.claimDue(10, lease).single()
        val later = clock.instant().plus(Duration.ofDays(1))

        shouldThrow<StaleClaimException> {
            store.reschedule(stale, SampleRetryJobs.parkedHistory(key, later), later)
        }
        shouldThrow<StaleClaimException> { store.finish(stale, SampleRetryJobs.approvedHistory(key, later)) }
        shouldThrow<StaleClaimException> { store.extendLease(stale, lease) }

        // The current holder is unaffected by the stale worker's attempts.
        val job = checkNotNull(store.find(id))
        job.history shouldBe current.job.history
        job.state shouldBe RetryJobState.SCHEDULED
        store.finish(current, SampleRetryJobs.approvedHistory(key, later))
        checkNotNull(store.find(id)).state shouldBe RetryJobState.DONE
    }

    test("a worker whose lease lapsed can still report if nobody took the job over") {
        val (clock, store) = seeded(due = Duration.ZERO)
        val claim = store.claimDue(10, lease).single()
        clock.advance(lease.multipliedBy(2))
        val later = clock.instant().plus(Duration.ofDays(1))

        store.reschedule(claim, SampleRetryJobs.parkedHistory(key, later), later)

        checkNotNull(store.find(id)).runAt shouldBe later
    }

    test("reschedule parks the job until the new time and releases the claim") {
        val (clock, store) = seeded(due = Duration.ZERO)
        val claim = store.claimDue(10, lease).single()
        val later = clock.instant().plus(Duration.ofDays(3))
        val history = SampleRetryJobs.parkedHistory(key, later)

        store.reschedule(claim, history, later)

        val job = checkNotNull(store.find(id))
        job.history shouldBe history
        job.runAt shouldBe later
        job.fence shouldBe claim.fence
        // The same claim cannot be settled twice.
        shouldThrow<StaleClaimException> { store.reschedule(claim, history, later) }
        shouldThrow<StaleClaimException> { store.finish(claim, SampleRetryJobs.approvedHistory(key, later)) }

        store.claimDue(10, lease).shouldBeEmpty()
        clock.advance(Duration.ofDays(3))
        store.claimDue(10, lease).single().fence shouldBe claim.fence + 1
    }

    test("a finished job is never claimed again and cannot be settled twice") {
        val (clock, store) = seeded(due = Duration.ZERO)
        val claim = store.claimDue(10, lease).single()
        val done = SampleRetryJobs.approvedHistory(key, clock.instant())

        store.finish(claim, done)

        clock.advance(Duration.ofDays(30))
        store.claimDue(10, lease).shouldBeEmpty()
        shouldThrow<StaleClaimException> { store.finish(claim, done) }
    }

    test("finish refuses a history that has not stopped") {
        val (clock, store) = seeded(due = Duration.ZERO)
        val claim = store.claimDue(10, lease).single()

        shouldThrow<IllegalArgumentException> {
            store.finish(claim, SampleRetryJobs.parkedHistory(key, clock.instant()))
        }
        checkNotNull(store.find(id)).state shouldBe RetryJobState.SCHEDULED
    }

    test("extending a lease keeps other workers out for the longer period") {
        val (clock, store) = seeded(due = Duration.ZERO)
        val claim = store.claimDue(10, lease).single()
        clock.advance(lease.minusSeconds(10))

        val extended = store.extendLease(claim, lease)
        extended.leaseExpiresAt shouldBe clock.instant().plus(lease)
        extended.fence shouldBe claim.fence

        clock.advance(Duration.ofMinutes(2))
        store.claimDue(10, lease).shouldBeEmpty()
        clock.advance(lease)
        store.claimDue(10, lease).single().fence shouldBe claim.fence + 1
    }

    test("claims go oldest run time first, up to the limit") {
        val clock = MutableClock()
        val store = newStore(clock)
        val start = clock.instant()
        listOf("c" to 3L, "a" to 1L, "d" to 4L, "b" to 2L).forEach { (name, minutes) ->
            val runAt = start.plus(Duration.ofMinutes(minutes))
            store.enqueue(SampleRetryJobs.request(name), SampleRetryJobs.parkedHistory(name, runAt), runAt)
        }
        clock.advance(Duration.ofHours(1))

        store.claimDue(3, lease).map { it.job.id.value }.shouldContainExactly("a", "b", "c")
        store.claimDue(3, lease).map { it.job.id.value }.shouldContainExactly("d")
    }

    test("claimDue rejects a non-positive limit or lease") {
        val (_, store) = seeded()
        shouldThrow<IllegalArgumentException> { store.claimDue(0, lease) }
        shouldThrow<IllegalArgumentException> { store.claimDue(1, Duration.ZERO) }
    }

    test("purge removes only finished jobs older than the cutoff") {
        val clock = MutableClock()
        val store = newStore(clock)
        val runAt = clock.instant()
        listOf("done-old", "done-new", "pending").forEach { name ->
            store.enqueue(SampleRetryJobs.request(name), SampleRetryJobs.parkedHistory(name, runAt), runAt)
        }
        val claims = store.claimDue(10, lease).associateBy { it.job.id.value }
        store.finish(checkNotNull(claims["done-old"]), SampleRetryJobs.approvedHistory("done-old", runAt))
        clock.advance(Duration.ofDays(10))
        store.finish(checkNotNull(claims["done-new"]), SampleRetryJobs.approvedHistory("done-new", runAt))

        store.purgeFinishedBefore(clock.instant().minus(Duration.ofDays(5))) shouldBe 1

        store.find(IdempotencyKey("done-old")).shouldBeNull()
        checkNotNull(store.find(IdempotencyKey("done-new"))).state shouldBe RetryJobState.DONE
        checkNotNull(store.find(IdempotencyKey("pending"))).state shouldBe RetryJobState.SCHEDULED
    }

    test("concurrent workers never claim the same job twice, and together claim every job") {
        val clock = MutableClock()
        val store = newStore(clock)
        val jobs = 60
        val runAt = clock.instant()
        repeat(jobs) { n ->
            val name = "job-$n"
            store.enqueue(SampleRetryJobs.request(name), SampleRetryJobs.parkedHistory(name, runAt), runAt)
        }
        val workers = 8
        val pool = Executors.newFixedThreadPool(workers)
        val start = CountDownLatch(1)
        val claimed = Collections.synchronizedList(mutableListOf<String>())
        try {
            val futures = List(workers) {
                pool.submit {
                    start.await()
                    while (true) {
                        val batch = store.claimDue(5, lease)
                        if (batch.isEmpty()) break
                        batch.forEach { claimed += it.job.id.value }
                    }
                }
            }
            start.countDown()
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        claimed shouldHaveSize jobs
        claimed.toSet() shouldHaveSize jobs
    }
}
