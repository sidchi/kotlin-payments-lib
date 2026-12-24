package io.github.sidchi.payments.idempotency.postgres

import io.github.sidchi.payments.compliance.Admission
import io.github.sidchi.payments.compliance.AttemptId
import io.github.sidchi.payments.compliance.AttemptLimit
import io.github.sidchi.payments.compliance.CredentialId
import io.github.sidchi.payments.compliance.Settlement
import io.github.sidchi.payments.compliance.testing.attemptLedgerContract
import io.github.sidchi.payments.domain.DeclineReason
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.gateway.ProcessorId
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.postgresql.ds.PGSimpleDataSource
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import javax.sql.DataSource

@EnabledIf(PostgresConfigured::class)
class PostgresAttemptLedgerSpec : FunSpec({
    /** Every call is a separate data source: a separate "instance" of the service with its own connections. */
    fun newDataSource(): DataSource = PGSimpleDataSource().apply { setURL(PostgresConfigured.url()) }

    val dataSource = newDataSource()
    PostgresRoutingSchema.create(dataSource)
    PostgresRoutingSchema.create(dataSource) // the DDL is idempotent

    fun truncate() = dataSource.connection.use { c ->
        c.createStatement().use { it.execute("TRUNCATE payment_attempts, payment_credential_locks") }
    }

    val t0 = Instant.parse("2026-12-01T00:00:00Z")
    val threePerDay = listOf(AttemptLimit(3, Duration.ofDays(1)))

    fun attempt(n: Int, processor: String = "meridian") =
        AttemptId(ProcessorId(processor), IdempotencyKey("key-$n"))

    // Every operation opens connections to a real server, so the randomised and repeated parts of the shared contract
    // run fewer rounds here than in memory; the arithmetic they exercise is shared code (AdmissionPolicy).
    include(
        attemptLedgerContract(propertyIterations = 10, concurrencyRounds = 25) {
            truncate()
            PostgresAttemptLedger(dataSource)
        },
    )

    test("instances racing for the last slots never admit more than the limit") {
        truncate()
        val instances = List(4) { PostgresAttemptLedger(newDataSource()) }
        val threads = 16
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(40) { round ->
                val credential = CredentialId("race-credential-$round")
                val start = CountDownLatch(1)
                val futures = List(threads) { n ->
                    pool.submit(
                        Callable {
                            start.await()
                            instances[n % instances.size].admit(credential, attempt(n), threePerDay, t0)
                        },
                    )
                }
                start.countDown()

                val results = futures.map { it.get() }
                results.count { it == Admission.Granted } shouldBe 3
                results.filter { it != Admission.Granted }.forEach {
                    it shouldBe Admission.LimitReached(t0.plus(Duration.ofDays(1)))
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    test("every limit binds across instances") {
        truncate()
        val limits = listOf(AttemptLimit(2, Duration.ofHours(1)), AttemptLimit(5, Duration.ofDays(1)))
        val instances = List(3) { PostgresAttemptLedger(newDataSource()) }
        val credential = CredentialId("two-limits")
        val pool = Executors.newFixedThreadPool(12)
        try {
            val start = CountDownLatch(1)
            val futures = List(12) { n ->
                pool.submit(
                    Callable {
                        start.await()
                        instances[n % instances.size].admit(credential, attempt(n), limits, t0)
                    },
                )
            }
            start.countDown()

            futures.map { it.get() }.count { it == Admission.Granted } shouldBe 2
        } finally {
            pool.shutdownNow()
        }
    }

    test("a same-key resend is granted by any instance at the limit and reserves nothing new") {
        truncate()
        val a = PostgresAttemptLedger(newDataSource())
        val b = PostgresAttemptLedger(newDataSource())
        val card = CredentialId("resend-credential")
        repeat(3) {
            a.admit(card, attempt(it), threePerDay, t0) shouldBe Admission.Granted
            a.settle(card, attempt(it), Settlement.Counted)
        }

        repeat(5) { b.admit(card, attempt(2), threePerDay, t0) shouldBe Admission.Granted }
        b.admit(card, attempt(3), threePerDay, t0).shouldBeInstanceOf<Admission.LimitReached>()
    }

    test("concurrent resends of one attempt are all granted and leave the limit untouched") {
        truncate()
        val instances = List(3) { PostgresAttemptLedger(newDataSource()) }
        val card = CredentialId("concurrent-resend")
        repeat(3) { instances[0].admit(card, attempt(it), threePerDay, t0) }
        val pool = Executors.newFixedThreadPool(12)
        try {
            val start = CountDownLatch(1)
            val futures = List(12) { n ->
                pool.submit(
                    Callable {
                        start.await()
                        instances[n % instances.size].admit(card, attempt(1), threePerDay, t0)
                    },
                )
            }
            start.countDown()

            futures.map { it.get() }.forEach { it shouldBe Admission.Granted }
        } finally {
            pool.shutdownNow()
        }
        instances[1].admit(card, attempt(3), threePerDay, t0).shouldBeInstanceOf<Admission.LimitReached>()
    }

    test("an attempt a crashed worker never settled keeps counting for every other instance") {
        truncate()
        val crashed = PostgresAttemptLedger(newDataSource())
        val survivor = PostgresAttemptLedger(newDataSource())
        val card = CredentialId("crashed-worker")
        repeat(3) { crashed.admit(card, attempt(it), threePerDay, t0) shouldBe Admission.Granted }

        survivor.admit(card, attempt(3), threePerDay, t0).shouldBeInstanceOf<Admission.LimitReached>()
    }

    test("a never-retry decline settled on one instance locks the credential for the others") {
        truncate()
        val a = PostgresAttemptLedger(newDataSource())
        val b = PostgresAttemptLedger(newDataSource())
        val card = CredentialId("locked-credential")
        a.admit(card, attempt(0), threePerDay, t0) shouldBe Admission.Granted
        a.settle(card, attempt(0), Settlement.NeverRetry(DeclineReason.SuspectedFraud))

        // The attempt that was already admitted can still be resolved.
        b.admit(card, attempt(0), threePerDay, t0) shouldBe Admission.Granted
        // Any other attempt is refused however much time passes.
        b.admit(card, attempt(1), threePerDay, t0.plus(Duration.ofDays(400))) shouldBe
            Admission.Locked(DeclineReason.SuspectedFraud)
    }

    test("the lock names the latest never-retry reason") {
        truncate()
        val ledger = PostgresAttemptLedger(dataSource)
        val card = CredentialId("relocked-credential")
        ledger.admit(card, attempt(0), threePerDay, t0)
        ledger.settle(card, attempt(0), Settlement.NeverRetry(DeclineReason.LostCard))
        ledger.settle(card, attempt(0), Settlement.NeverRetry(DeclineReason.StolenCard))

        ledger.admit(card, attempt(1), threePerDay, t0) shouldBe Admission.Locked(DeclineReason.StolenCard)
    }

    test("purgeAttemptsBefore deletes aged-out attempts and keeps locks") {
        truncate()
        val ledger = PostgresAttemptLedger(dataSource)
        // A window longer than the test's timeline, so admission itself never prunes and only the purge deletes.
        val limits = listOf(AttemptLimit(3, Duration.ofDays(10)))
        val day3 = t0.plus(Duration.ofDays(3))
        val card = CredentialId("purged-credential")
        ledger.admit(card, attempt(0), limits, t0) shouldBe Admission.Granted
        ledger.settle(card, attempt(0), Settlement.Counted)
        ledger.admit(card, attempt(1), limits, day3) shouldBe Admission.Granted
        val locked = CredentialId("purged-but-locked")
        ledger.admit(locked, attempt(0), limits, t0)
        ledger.settle(locked, attempt(0), Settlement.NeverRetry(DeclineReason.LostCard))

        ledger.purgeAttemptsBefore(t0.plus(Duration.ofDays(2))) shouldBe 2

        ledger.admit(locked, attempt(9), limits, day3) shouldBe Admission.Locked(DeclineReason.LostCard)
        // Only the recent attempt is left, so two more fit and the third does not.
        ledger.admit(card, attempt(2), limits, day3) shouldBe Admission.Granted
        ledger.admit(card, attempt(3), limits, day3) shouldBe Admission.Granted
        ledger.admit(card, attempt(4), limits, day3).shouldBeInstanceOf<Admission.LimitReached>()
    }

    test("different credentials never wait for each other's limits") {
        truncate()
        val ledger = PostgresAttemptLedger(dataSource)
        repeat(3) { ledger.admit(CredentialId("busy"), attempt(it), threePerDay, t0) }

        ledger.admit(CredentialId("quiet"), attempt(0), threePerDay, t0) shouldBe Admission.Granted
    }
})
