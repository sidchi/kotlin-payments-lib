package io.github.sidchi.payments.refund.testing

import io.github.sidchi.payments.domain.Currency
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.domain.Money
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.github.sidchi.payments.refund.ClaimResult
import io.github.sidchi.payments.refund.OriginalCharge
import io.github.sidchi.payments.refund.RefundBalance
import io.github.sidchi.payments.refund.RefundLedger
import io.github.sidchi.payments.refund.RejectionReason
import io.github.sidchi.payments.refund.ReversalRecord
import io.github.sidchi.payments.refund.ReversalRequest
import io.github.sidchi.payments.refund.ReversalStatus
import io.github.sidchi.payments.refund.ReversalType
import io.github.sidchi.payments.refund.SettlementStatus
import io.kotest.core.factory.TestFactory
import io.kotest.core.spec.style.funSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import java.time.Clock
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * Behaviour every [RefundLedger] must have. Include it from a spec with a factory that returns an **empty** ledger
 * reading the given clock:
 *
 * ```kotlin
 * class MyLedgerSpec : FunSpec({ include(refundLedgerContract { clock -> MyLedger(clock) }) })
 * ```
 */
public fun refundLedgerContract(propertyIterations: Int = 500, newLedger: (Clock) -> RefundLedger): TestFactory =
    funSpec {
        val lease = Duration.ofSeconds(60)
        val charge = OriginalCharge(ProcessorId("meridian"), "mer_ch_synthetic_1", usd(10_000))

        fun request(key: String, minor: Long? = null, of: OriginalCharge = charge) =
            ReversalRequest(IdempotencyKey(key), of, minor?.let(::usd))

        fun RefundLedger.take(
            request: ReversalRequest,
            status: SettlementStatus = SettlementStatus.SETTLED,
        ): ReversalRecord = claim(request, status, lease).shouldBeInstanceOf<ClaimResult.Claimed>().record

        test("a claim reserves its amount until it is settled one way or the other") {
            val ledger = newLedger(MutableClock())
            val done = ledger.take(request("a", 3_000))
            val refused = ledger.take(request("b", 2_000))
            ledger.take(request("c", 1_000))
            ledger.balance(charge) shouldBe RefundBalance(charge.amount, usd(0), usd(6_000))

            ledger.succeed(done, "re_1") shouldBe true
            ledger.reject(refused, RejectionReason.REFUSED) shouldBe true

            ledger.balance(charge) shouldBe RefundBalance(charge.amount, usd(3_000), usd(1_000))
            ledger.find(IdempotencyKey("a"))?.reversalId shouldBe "re_1"
            ledger.find(IdempotencyKey("b"))?.rejection shouldBe RejectionReason.REFUSED
        }

        test("nothing beyond the refundable balance is reserved") {
            val ledger = newLedger(MutableClock())
            ledger.take(request("a", 9_000))

            ledger.claim(request("b", 1_001), SettlementStatus.SETTLED, lease) shouldBe
                ClaimResult.Refused(RejectionReason.EXCEEDS_BALANCE)
            ledger.find(IdempotencyKey("b")).shouldBeNull()
            ledger.take(request("c", 1_000))
        }

        test("a request without an amount takes the remainder and keeps it on retry") {
            val clock = MutableClock()
            val ledger = newLedger(clock)
            ledger.take(request("a", 4_000))
            ledger.take(request("rest")).amount shouldBe usd(6_000)
            clock.advance(lease)

            ledger.take(request("rest")).amount shouldBe usd(6_000)
        }

        test("void, refund or neither follows the settlement status") {
            val ledger = newLedger(MutableClock())
            ledger.claim(request("partial", 100), SettlementStatus.UNSETTLED, lease) shouldBe
                ClaimResult.Refused(RejectionReason.NOT_SETTLED)
            ledger.claim(request("unsure", 100), SettlementStatus.UNKNOWN, lease) shouldBe
                ClaimResult.Refused(RejectionReason.SETTLEMENT_UNKNOWN)

            ledger.take(request("full"), SettlementStatus.UNSETTLED).type shouldBe ReversalType.VOID
        }

        test("one key means one reversal") {
            val ledger = newLedger(MutableClock())
            val first = ledger.take(request("a", 100))

            ledger.claim(request("a", 100), SettlementStatus.SETTLED, lease) shouldBe
                ClaimResult.InProgress(first.leaseExpiresAt)
            ledger.claim(request("a", 200), SettlementStatus.SETTLED, lease) shouldBe ClaimResult.KeyReused
            ledger.claim(request("a"), SettlementStatus.SETTLED, lease) shouldBe ClaimResult.KeyReused
            val other = OriginalCharge(charge.processorId, "mer_ch_synthetic_2", charge.amount)
            ledger.claim(request("a", 100, other), SettlementStatus.SETTLED, lease) shouldBe ClaimResult.KeyReused

            ledger.succeed(first, "re_1")
            ledger.claim(request("a", 100), SettlementStatus.SETTLED, lease)
                .shouldBeInstanceOf<ClaimResult.Completed>().record.reversalId shouldBe "re_1"
        }

        test("a charge keeps the amount it was first seen with") {
            val ledger = newLedger(MutableClock())
            ledger.take(request("a", 100))
            val inflated = charge.copy(amount = usd(90_000))

            ledger.claim(request("b", 100, inflated), SettlementStatus.SETTLED, lease) shouldBe
                ClaimResult.Refused(RejectionReason.CHARGE_MISMATCH)
        }

        test("after a takeover the old holder can no longer free the reservation") {
            val clock = MutableClock()
            val ledger = newLedger(clock)
            val stale = ledger.take(request("a", 100))
            clock.advance(lease)
            val current = ledger.take(request("a", 100))
            current.attempt shouldBe 2

            ledger.release(stale) shouldBe false
            ledger.reject(stale, RejectionReason.REFUSED) shouldBe false
            ledger.switchType(stale, ReversalType.VOID).shouldBeNull()
            // Not even the current holder may: the first send might still have happened.
            ledger.release(current) shouldBe false
            ledger.balance(charge).pending shouldBe usd(100)
            // A success is a fact, whoever reports it.
            ledger.succeed(stale, "re_1") shouldBe true
            ledger.find(IdempotencyKey("a"))?.status shouldBe ReversalStatus.SUCCEEDED
        }

        test("a released first attempt is forgotten") {
            val ledger = newLedger(MutableClock())
            ledger.release(ledger.take(request("a", 100))) shouldBe true

            ledger.find(IdempotencyKey("a")).shouldBeNull()
            ledger.balance(charge).available shouldBe charge.amount
        }

        test("a switched type is stored, and only that type can then succeed") {
            val ledger = newLedger(MutableClock())
            val voiding = ledger.take(request("a"), SettlementStatus.UNSETTLED)
            val refunding = checkNotNull(ledger.switchType(voiding, ReversalType.REFUND))

            ledger.find(IdempotencyKey("a"))?.type shouldBe ReversalType.REFUND
            ledger.succeed(voiding, "void_1") shouldBe false
            ledger.succeed(refunding, "re_1") shouldBe true
        }

        test("concurrent partial refunds never reserve more than was charged") {
            val pool = Executors.newFixedThreadPool(12)
            try {
                checkAll(propertyIterations, Arb.list(Arb.long(1L..6_000L), 2..12)) { amounts ->
                    val ledger = newLedger(MutableClock())
                    val start = CountDownLatch(1)
                    val futures = amounts.mapIndexed { i, minor ->
                        pool.submit(
                            Callable {
                                start.await()
                                minor to ledger.claim(request("r$i", minor), SettlementStatus.SETTLED, lease)
                            },
                        )
                    }
                    start.countDown()
                    val results = futures.map { it.get() }

                    val reserved = results.filter { it.second is ClaimResult.Claimed }.sumOf { it.first }
                    val balance = ledger.balance(charge)
                    balance.pending shouldBe usd(reserved)
                    balance.available.isNegative shouldBe false
                    // Nothing is released here, so every refusal must still not fit.
                    results.filter { it.second !is ClaimResult.Claimed }.forEach { (minor, result) ->
                        result shouldBe ClaimResult.Refused(RejectionReason.EXCEEDS_BALANCE)
                        usd(minor) shouldBeGreaterThan balance.available
                    }
                }
            } finally {
                pool.shutdownNow()
            }
        }

        test("concurrent claims of one key reserve it once") {
            val pool = Executors.newFixedThreadPool(12)
            try {
                repeat(30) {
                    val ledger = newLedger(MutableClock())
                    val start = CountDownLatch(1)
                    val futures = List(12) {
                        pool.submit(
                            Callable {
                                start.await()
                                ledger.claim(request("same", 7_000), SettlementStatus.SETTLED, lease)
                            },
                        )
                    }
                    start.countDown()
                    val results = futures.map { it.get() }

                    results.filterIsInstance<ClaimResult.Claimed>() shouldHaveSize 1
                    results.filterIsInstance<ClaimResult.InProgress>() shouldHaveSize 11
                    ledger.balance(charge).pending shouldBe usd(7_000)
                }
            } finally {
                pool.shutdownNow()
            }
        }
    }

private fun usd(minor: Long): Money = Money(minor, Currency.USD)
