package io.github.sidchi.payments.idempotency.postgres

import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.Currency
import io.github.sidchi.payments.domain.Decline
import io.github.sidchi.payments.domain.DeclineReason
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.domain.Money
import io.github.sidchi.payments.gateway.GatewayCapabilities
import io.github.sidchi.payments.gateway.PaymentGateway
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.github.sidchi.payments.idempotency.testing.SampleCharges
import io.github.sidchi.payments.retry.RetryEngine
import io.github.sidchi.payments.retry.RetryOutcome
import io.github.sidchi.payments.retry.RetryPolicy
import io.github.sidchi.payments.retry.StopReason
import io.github.sidchi.payments.retry.scheduler.RetryJobState
import io.github.sidchi.payments.retry.scheduler.RetryScheduler
import io.github.sidchi.payments.retry.scheduler.StaleClaimException
import io.github.sidchi.payments.retry.scheduler.testing.SampleRetryJobs
import io.github.sidchi.payments.retry.scheduler.testing.retryJobStoreContract
import io.github.sidchi.payments.time.Sleeper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.postgresql.ds.PGSimpleDataSource
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.random.Random

/**
 * A processor that, like a real one, remembers the result of every idempotency key: a repeated key replays the stored
 * result instead of moving money again. The first attempt on any run declines for insufficient funds; later attempts
 * are approved. [approvals] counts how many times money actually moved.
 */
private class IdempotentProcessor : PaymentGateway {
    private val results = ConcurrentHashMap<IdempotencyKey, ChargeResult>()
    val approvals = AtomicInteger()

    override val processorId = ProcessorId("sim")
    override val capabilities = GatewayCapabilities.all()

    override fun charge(request: ChargeRequest): ChargeResult {
        return results.computeIfAbsent(request.idempotencyKey) { key ->
            if (!key.value.contains(":retry-")) {
                ChargeResult.Declined(key, Decline(DeclineReason.InsufficientFunds))
            } else {
                approvals.incrementAndGet()
                ChargeResult.Approved(key, "ch_sim_${key.value}", Money.of("19.99", Currency.USD))
            }
        }
    }

    override fun lookup(idempotencyKey: IdempotencyKey): ChargeResult? = results[idempotencyKey]

    /**
     * A view of the same processor state whose callers crash after every approval: the charge reaches the processor
     * and is recorded there, then the worker dies before it can record anything itself.
     */
    fun asCrashing(): PaymentGateway {
        val delegate = this
        return object : PaymentGateway by delegate {
            override fun charge(request: ChargeRequest): ChargeResult {
                val result = delegate.charge(request)
                check(result !is ChargeResult.Approved) { "worker died after the processor approved" }
                return result
            }
        }
    }
}

/** Runs the shared store contract, then the failure scenarios that only a real database can prove. */
@EnabledIf(PostgresConfigured::class)
class PostgresRetryJobStoreSpec : FunSpec({
    val dataSource: DataSource = PGSimpleDataSource().apply { setURL(PostgresConfigured.url()) }
    PostgresRetrySchema.create(dataSource)
    PostgresRetrySchema.create(dataSource) // the DDL is idempotent

    fun truncate() = dataSource.connection.use { c ->
        c.createStatement().use { it.execute("TRUNCATE payment_retry_jobs") }
    }

    val lease = Duration.ofMinutes(5)

    fun engine(gateway: PaymentGateway, clock: MutableClock, seed: Long = 1) =
        RetryEngine(gateway, RetryPolicy(), clock, Sleeper.NONE, random = Random(seed))

    include(
        retryJobStoreContract { clock ->
            truncate()
            PostgresRetryJobStore(dataSource, clock)
        },
    )

    test("request and history are queryable as flat jsonb") {
        truncate()
        val clock = MutableClock()
        val store = PostgresRetryJobStore(dataSource, clock)
        val runAt = clock.instant().plusSeconds(60)
        val id = "jsonb-check"
        store.enqueue(SampleRetryJobs.request(id), SampleRetryJobs.parkedHistory(id, runAt), runAt)

        val row = dataSource.connection.use { c ->
            c.prepareStatement(
                "SELECT request->>'amount.currency', history->>'attempts', history->>'a2.r.decline.reason' " +
                    "FROM payment_retry_jobs WHERE id = ?",
            ).use { st ->
                st.setString(1, "jsonb-check")
                st.executeQuery().use { rs ->
                    rs.next() shouldBe true
                    Triple(rs.getString(1), rs.getString(2), rs.getString(3))
                }
            }
        }
        row shouldBe Triple("USD", "2", "insufficient_funds")
    }

    test("the table rejects a finished job that still holds a lease") {
        truncate()
        val inserted = runCatching {
            dataSource.connection.use { c ->
                c.createStatement().use {
                    it.execute(
                        "INSERT INTO payment_retry_jobs (id, request, history, state, run_at, fence, claims, " +
                            "lease_expires_at, created_at, updated_at) VALUES ('k', '{}', '{}', 'DONE', now(), 1, 1, " +
                            "now(), now(), now())",
                    )
                }
            }
        }
        inserted.isFailure shouldBe true
    }

    test("claiming skips rows another worker has locked instead of waiting for them") {
        truncate()
        val clock = MutableClock()
        val store = PostgresRetryJobStore(dataSource, clock)
        val runAt = clock.instant()
        listOf("locked", "free").forEach {
            store.enqueue(SampleRetryJobs.request(it), SampleRetryJobs.parkedHistory(it, runAt), runAt)
        }

        val pool = Executors.newSingleThreadExecutor()
        try {
            dataSource.connection.use { holder ->
                holder.autoCommit = false
                holder.prepareStatement("SELECT id FROM payment_retry_jobs WHERE id = 'locked' FOR UPDATE").use {
                    it.executeQuery().use { rs -> rs.next() shouldBe true }
                }

                // With the row locked, a blocking claim would hang here; SKIP LOCKED returns the other job at once.
                val claimed = pool.submit<List<String>> {
                    store.claimDue(10, lease).map { it.job.id.value }
                }.get(10, TimeUnit.SECONDS)
                claimed shouldContainExactly listOf("free")

                holder.commit()
            }
        } finally {
            pool.shutdownNow()
        }

        store.claimDue(10, lease).map { it.job.id.value } shouldContainExactly listOf("locked")
    }

    test("a worker that dies after the processor approved is replaced without charging twice") {
        truncate()
        val clock = MutableClock()
        val request = SampleCharges.request("sub_crash:renewal")
        val processor = IdempotentProcessor()

        // A billing run hits an insufficient-funds decline and parks the retry in the database.
        val first = engine(processor, clock).execute(request).shouldBeInstanceOf<RetryOutcome.Scheduled>()
        RetryScheduler(PostgresRetryJobStore(dataSource, clock), engine(processor, clock), lease)
            .schedule(request, first)
        clock.advance(Duration.between(clock.instant(), first.nextAttemptAt))

        // Worker A runs the retry; the processor approves, then A dies before persisting anything.
        val storeA = PostgresRetryJobStore(dataSource, clock)
        val crashed = RetryScheduler(storeA, engine(processor.asCrashing(), clock), lease).runDue()
        crashed.errored shouldBe 1
        processor.approvals.get() shouldBe 1
        checkNotNull(storeA.find(request.idempotencyKey)).history.attempts.size shouldBe 1 // nothing was saved

        // Worker B (another process, its own store and engine) must wait for the lease, then takes the job over.
        val storeB = PostgresRetryJobStore(dataSource, clock)
        val workerB = RetryScheduler(storeB, engine(processor, clock, seed = 2), lease)
        workerB.runDue().claimed shouldBe 0
        clock.advance(lease)
        workerB.runDue().succeeded shouldBe 1

        processor.approvals.get() shouldBe 1 // the retry key made B's resend a replay
        val job = checkNotNull(storeB.find(request.idempotencyKey))
        job.state shouldBe RetryJobState.DONE
        job.history.stopReason shouldBe StopReason.APPROVED
        job.fence shouldBe 2
        job.claims shouldBe 2
    }

    test("a stalled worker that wakes up after a takeover cannot overwrite the new owner's result") {
        truncate()
        val clock = MutableClock()
        val request = SampleCharges.request("sub_zombie:renewal")
        val processor = IdempotentProcessor()
        val first = engine(processor, clock).execute(request).shouldBeInstanceOf<RetryOutcome.Scheduled>()
        val storeA = PostgresRetryJobStore(dataSource, clock)
        storeA.enqueue(request, first.history, first.nextAttemptAt)
        clock.advance(Duration.between(clock.instant(), first.nextAttemptAt))

        val zombie = storeA.claimDue(1, lease).single() // worker A claims, then stalls (GC pause, partition)
        clock.advance(lease)
        val storeB = PostgresRetryJobStore(dataSource, clock)
        RetryScheduler(storeB, engine(processor, clock), lease).runDue().succeeded shouldBe 1
        val settled = checkNotNull(storeB.find(request.idempotencyKey))

        // A wakes up with a stale history in hand and tries to park the run again.
        val later = clock.instant().plus(Duration.ofDays(1))
        shouldThrow<StaleClaimException> { storeA.reschedule(zombie, zombie.job.history, later) }
        shouldThrow<StaleClaimException> { storeA.finish(zombie, settled.history) }

        checkNotNull(storeB.find(request.idempotencyKey)) shouldBe settled
        processor.approvals.get() shouldBe 1
    }

    test("several workers draining a backlog together charge every customer exactly once") {
        truncate()
        val clock = MutableClock()
        val processor = IdempotentProcessor()
        val customers = 40
        val parker = RetryScheduler(PostgresRetryJobStore(dataSource, clock), engine(processor, clock), lease)
        var latest = clock.instant()
        repeat(customers) { n ->
            val request = SampleCharges.request("sub_$n:renewal")
            val parked = engine(processor, clock).execute(request).shouldBeInstanceOf<RetryOutcome.Scheduled>()
            parker.schedule(request, parked)
            if (parked.nextAttemptAt > latest) latest = parked.nextAttemptAt
        }
        clock.advance(Duration.between(clock.instant(), latest))

        val workers = 4
        val processed = AtomicInteger()
        val pool = Executors.newFixedThreadPool(workers)
        try {
            val futures = List(workers) { w ->
                pool.submit {
                    // Each worker is its own "process": separate store, engine and scheduler over the same database.
                    val scheduler = RetryScheduler(
                        PostgresRetryJobStore(dataSource, clock),
                        engine(processor, clock, seed = w.toLong()),
                        lease,
                        batchSize = 3,
                    )
                    while (true) {
                        val report = scheduler.runDue()
                        if (report.claimed == 0) break
                        processed.addAndGet(report.succeeded)
                    }
                }
            }
            futures.forEach { it.get(60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        processed.get() shouldBe customers
        processor.approvals.get() shouldBe customers
        val store = PostgresRetryJobStore(dataSource, clock)
        (0 until customers).forEach { n ->
            val job = checkNotNull(store.find(IdempotencyKey("sub_$n:renewal")))
            job.state shouldBe RetryJobState.DONE
            job.claims shouldBe 1
        }
    }
})
