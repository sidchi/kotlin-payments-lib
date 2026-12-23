package io.github.sidchi.payments.compliance.testing

import io.github.sidchi.payments.compliance.Admission
import io.github.sidchi.payments.compliance.AttemptId
import io.github.sidchi.payments.compliance.AttemptLedger
import io.github.sidchi.payments.compliance.AttemptLimit
import io.github.sidchi.payments.compliance.CredentialId
import io.github.sidchi.payments.compliance.Settlement
import io.github.sidchi.payments.domain.DeclineReason
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.gateway.ProcessorId
import io.kotest.core.factory.TestFactory
import io.kotest.core.spec.style.funSpec
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * Behaviour every [AttemptLedger] must have. Include it from a spec with a factory that returns an **empty** ledger
 * on every call:
 *
 * ```kotlin
 * class MyLedgerSpec : FunSpec({ include(attemptLedgerContract { MyLedger() }) })
 * ```
 *
 * Slower stores can lower [propertyIterations] and [concurrencyRounds]; the in-memory defaults are what the core
 * module runs.
 */
public fun attemptLedgerContract(
    propertyIterations: Int = 1000,
    concurrencyRounds: Int = 200,
    newLedger: () -> AttemptLedger,
): TestFactory = funSpec {
    val t0 = Instant.parse("2026-12-01T00:00:00Z")
    val card = CredentialId("synthetic-credential-1")
    val threePerDay = listOf(AttemptLimit(3, Duration.ofDays(1)))

    fun attempt(n: Int, processor: String = "meridian") =
        AttemptId(ProcessorId(processor), IdempotencyKey("key-$n"))

    fun AttemptLedger.send(
        n: Int,
        settlement: Settlement = Settlement.Counted,
        at: Instant = t0,
        limits: List<AttemptLimit> = threePerDay,
    ): Admission = admit(card, attempt(n), limits, at).also {
        if (it == Admission.Granted) settle(card, attempt(n), settlement)
    }

    test("admits up to the limit and then says when the next slot opens") {
        val ledger = newLedger()
        repeat(3) { ledger.send(it, at = t0.plusSeconds(it * 60L)) shouldBe Admission.Granted }

        ledger.send(3, at = t0.plusSeconds(600)) shouldBe Admission.LimitReached(t0.plus(Duration.ofDays(1)))
    }

    test("the window rolls: a slot opens exactly when the oldest attempt ages out") {
        val ledger = newLedger()
        repeat(3) { ledger.send(it, at = t0.plusSeconds(it * 60L)) }
        val opens = t0.plus(Duration.ofDays(1))

        ledger.send(3, at = opens.minusMillis(1)).shouldBeInstanceOf<Admission.LimitReached>()
        ledger.send(3, at = opens) shouldBe Admission.Granted
        ledger.send(4, at = opens) shouldBe Admission.LimitReached(opens.plusSeconds(60))
    }

    test("a refused attempt reserves nothing") {
        val ledger = newLedger()
        repeat(3) { ledger.send(it) }
        repeat(20) { ledger.send(100 + it, at = t0.plusSeconds(1)) }

        ledger.send(3, at = t0.plus(Duration.ofDays(1))) shouldBe Admission.Granted
    }

    test("with several limits, retryAt is when all of them have room") {
        val limits = listOf(AttemptLimit(2, Duration.ofHours(1)), AttemptLimit(3, Duration.ofDays(1)))
        val ledger = newLedger()
        ledger.send(0, limits = limits)
        ledger.send(1, limits = limits)
        ledger.send(2, limits = limits) shouldBe Admission.LimitReached(t0.plus(Duration.ofHours(1)))

        val later = t0.plus(Duration.ofHours(2))
        ledger.send(2, at = later, limits = limits) shouldBe Admission.Granted
        ledger.send(3, at = later, limits = limits) shouldBe Admission.LimitReached(t0.plus(Duration.ofDays(1)))
    }

    test("approvals don't use up the allowance") {
        val ledger = newLedger()
        repeat(50) { ledger.send(it, Settlement.Approved) shouldBe Admission.Granted }
    }

    test("sends that never reached the issuer give their slot back") {
        val ledger = newLedger()
        repeat(50) { ledger.send(it, Settlement.NotSent) shouldBe Admission.Granted }
    }

    test("an admitted attempt counts before it settles") {
        val ledger = newLedger()
        repeat(3) { ledger.admit(card, attempt(it), threePerDay, t0) shouldBe Admission.Granted }

        ledger.admit(card, attempt(3), threePerDay, t0).shouldBeInstanceOf<Admission.LimitReached>()
    }

    test("a same-key resend is admitted at the limit and reserves nothing new") {
        val ledger = newLedger()
        repeat(3) { ledger.send(it) }

        repeat(5) { ledger.send(2) shouldBe Admission.Granted }
        ledger.send(3, at = t0.plus(Duration.ofDays(1))) shouldBe Admission.Granted
    }

    test("a 503 on a resend does not erase the earlier timeout under the same key") {
        val ledger = newLedger()
        ledger.send(0, Settlement.Counted)
        ledger.send(0, Settlement.NotSent)

        ledger.send(1)
        ledger.send(2)
        ledger.send(3).shouldBeInstanceOf<Admission.LimitReached>()
    }

    test("a 503 does not release the slot while another send under the same key is in flight") {
        val ledger = newLedger()
        ledger.admit(card, attempt(0), threePerDay, t0)
        ledger.admit(card, attempt(0), threePerDay, t0)
        ledger.settle(card, attempt(0), Settlement.NotSent)

        ledger.send(1)
        ledger.send(2)
        ledger.send(3).shouldBeInstanceOf<Admission.LimitReached>()
    }

    test("a resend that comes back approved stops the attempt counting") {
        val ledger = newLedger()
        repeat(3) { ledger.send(it) }
        ledger.send(2, Settlement.Approved)

        ledger.send(3) shouldBe Admission.Granted
    }

    test("the same key at another processor is a separate attempt") {
        val ledger = newLedger()
        repeat(3) { ledger.send(it) }

        ledger.admit(card, attempt(0, processor = "tessera"), threePerDay, t0)
            .shouldBeInstanceOf<Admission.LimitReached>()
    }

    test("a never-retry decline locks the credential, however much time passes") {
        val ledger = newLedger()
        ledger.send(0, Settlement.NeverRetry(DeclineReason.StolenCard))

        ledger.send(1, at = t0.plus(Duration.ofDays(3650))) shouldBe Admission.Locked(DeclineReason.StolenCard)
    }

    test("a lock still lets an already admitted key be resolved") {
        val ledger = newLedger()
        ledger.send(0, Settlement.Counted)
        ledger.send(1, Settlement.NeverRetry(DeclineReason.LostCard))

        ledger.admit(card, attempt(0), threePerDay, t0) shouldBe Admission.Granted
    }

    test("credentials are independent") {
        val ledger = newLedger()
        ledger.send(0, Settlement.NeverRetry(DeclineReason.StolenCard))

        ledger.admit(CredentialId("synthetic-credential-2"), attempt(1), threePerDay, t0) shouldBe Admission.Granted
    }

    test("no rolling window ever holds more counted attempts than its limit") {
        val limits = listOf(AttemptLimit(3, Duration.ofMinutes(10)), AttemptLimit(8, Duration.ofHours(2)))
        checkAll(PropTestConfig(iterations = propertyIterations), Arb.list(Arb.int(0..45), 1..120)) { gapsInMinutes ->
            val ledger = newLedger()
            val admitted = mutableListOf<Instant>()
            var now = t0
            gapsInMinutes.forEachIndexed { index, gap ->
                now = now.plus(Duration.ofMinutes(gap.toLong()))
                if (ledger.send(index, at = now, limits = limits) == Admission.Granted) admitted += now
                limits.forEach { limit ->
                    admitted.count { it.isAfter(now.minus(limit.window)) } shouldBeLessThanOrEqualTo limit.maxAttempts
                }
            }
        }
    }

    test("concurrent admissions on one credential never exceed the limit") {
        val threads = 16
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(concurrencyRounds) {
                val ledger = newLedger()
                val start = CountDownLatch(1)
                val futures = List(threads) { n ->
                    pool.submit(
                        Callable {
                            start.await()
                            ledger.admit(card, attempt(n), threePerDay, t0)
                        },
                    )
                }
                start.countDown()
                futures.count { it.get() == Admission.Granted } shouldBe 3
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
