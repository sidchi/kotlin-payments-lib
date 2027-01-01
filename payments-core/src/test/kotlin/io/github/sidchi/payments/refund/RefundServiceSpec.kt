package io.github.sidchi.payments.refund

import io.github.sidchi.payments.domain.Currency
import io.github.sidchi.payments.domain.FailureReason
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.domain.Money
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.gateway.mock.MockReversalProcessor
import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.pair
import io.kotest.property.checkAll
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

class RefundServiceSpec : FunSpec({
    val lease = Duration.ofSeconds(60)
    val meridian = ProcessorId("meridian")
    val chargeId = "mer_ch_synthetic_1"
    val charge = OriginalCharge(meridian, chargeId, usd(10_000))

    fun harness(gatewayFor: (MockReversalProcessor) -> ReversalGateway = { it }): Harness {
        val processor = MockReversalProcessor(meridian).apply { register(charge) }
        val clock = MutableClock()
        val ledger = InMemoryRefundLedger(clock)
        return Harness(processor, ledger, clock, RefundService(listOf(gatewayFor(processor)), ledger, lease))
    }

    fun request(key: String, minor: Long? = null) =
        ReversalRequest(IdempotencyKey(key), charge, minor?.let(::usd))

    fun ReversalOutcome.succeeded(): ReversalRecord = shouldBeInstanceOf<ReversalOutcome.Succeeded>().record

    test("a full reversal before settlement is a void") {
        val h = harness()

        h.service.reverse(request("cancel")).succeeded().type shouldBe ReversalType.VOID
        h.processor.reversed(chargeId) shouldBe charge.amount
        h.service.reverse(request("again", 100)) shouldBe
            ReversalOutcome.Rejected(RejectionReason.EXCEEDS_BALANCE)
    }

    test("after settlement, partial refunds add up to the charge and no further") {
        val h = harness()
        h.processor.settle(chargeId)

        h.service.reverse(request("first", 2_500)).succeeded().type shouldBe ReversalType.REFUND
        h.service.reverse(request("rest")).succeeded().amount shouldBe usd(7_500)
        h.service.reverse(request("one-more", 1)) shouldBe
            ReversalOutcome.Rejected(RejectionReason.EXCEEDS_BALANCE)
        h.processor.reversed(chargeId) shouldBe charge.amount
    }

    test("a retry of a finished reversal replays it without moving money again") {
        val h = harness()
        h.processor.settle(chargeId)
        val first = h.service.reverse(request("a", 100)).succeeded()

        h.service.reverse(request("a", 100)) shouldBe ReversalOutcome.Succeeded(first, replayed = true)
        h.processor.reversed(chargeId) shouldBe usd(100)
    }

    test("a partial refund of an unsettled charge works once it settles") {
        val h = harness()
        h.service.reverse(request("a", 100)) shouldBe ReversalOutcome.Rejected(RejectionReason.NOT_SETTLED)

        h.processor.settle(chargeId)

        h.service.reverse(request("a", 100)).succeeded().amount shouldBe usd(100)
    }

    test("a void that loses the race with settlement becomes a refund") {
        // The status is read first, then the batch closes before the void arrives.
        val h = harness { processor ->
            object : ReversalGateway by processor {
                override fun settlementStatus(chargeId: String): SettlementStatus =
                    processor.settlementStatus(chargeId).also { processor.settle(chargeId) }
            }
        }

        val record = h.service.reverse(request("cancel")).succeeded()

        record.type shouldBe ReversalType.REFUND
        h.ledger.find(IdempotencyKey("cancel"))?.type shouldBe ReversalType.REFUND
        h.processor.reversed(chargeId) shouldBe charge.amount
    }

    test("a lost response keeps the amount reserved until a retry finds the refund") {
        val h = harness()
        h.processor.settle(chargeId)
        h.processor.failNext(FailureReason.TIMEOUT, processed = true)

        h.service.reverse(request("a", 6_000)).shouldBeInstanceOf<ReversalOutcome.Unresolved>()
        h.service.reverse(request("b", 6_000)) shouldBe ReversalOutcome.Rejected(RejectionReason.EXCEEDS_BALANCE)
        h.service.reverse(request("a", 6_000)).shouldBeInstanceOf<ReversalOutcome.InProgress>()

        h.clock.advance(lease)

        h.service.reverse(request("a", 6_000)).succeeded().amount shouldBe usd(6_000)
        h.processor.reversed(chargeId) shouldBe usd(6_000)
    }

    test("a timeout that never reached the processor is resent under the same key") {
        val h = harness()
        h.processor.failNext(FailureReason.TIMEOUT)
        h.service.reverse(request("cancel")).shouldBeInstanceOf<ReversalOutcome.Unresolved>()
        h.clock.advance(lease)

        h.service.reverse(request("cancel")).succeeded().type shouldBe ReversalType.VOID
        h.processor.reversed(chargeId) shouldBe charge.amount
    }

    test("a void with an unknown outcome is resolved as a void even after settlement") {
        val h = harness()
        h.processor.failNext(FailureReason.NETWORK_ERROR, processed = true)
        h.service.reverse(request("cancel"))
        h.processor.settle(chargeId)
        h.clock.advance(lease)

        h.service.reverse(request("cancel")).succeeded().type shouldBe ReversalType.VOID
        h.processor.reversed(chargeId) shouldBe charge.amount
    }

    test("a 503 on the first send returns the reservation") {
        val h = harness()
        h.processor.settle(chargeId)
        h.processor.failNext(FailureReason.PROCESSOR_UNAVAILABLE)

        h.service.reverse(request("a", 100)) shouldBe
            ReversalOutcome.NotAttempted(FailureReason.PROCESSOR_UNAVAILABLE)
        h.ledger.balance(charge).available shouldBe charge.amount
    }

    test("a 503 on a resend does not: the timed-out send may still have happened") {
        val h = harness()
        h.processor.settle(chargeId)
        h.processor.failNext(FailureReason.TIMEOUT)
        h.service.reverse(request("a", 100))
        h.clock.advance(lease)
        h.processor.failNext(FailureReason.PROCESSOR_UNAVAILABLE)

        h.service.reverse(request("a", 100)).shouldBeInstanceOf<ReversalOutcome.Unresolved>()
        h.ledger.balance(charge).pending shouldBe usd(100)
    }

    test("a processor refusal is final and frees the amount") {
        // The processor never heard of this charge (say it was made on another merchant account).
        val h = harness { SettledElsewhere(MockReversalProcessor(meridian)) }

        h.service.reverse(request("a", 100)) shouldBe ReversalOutcome.Rejected(RejectionReason.REFUSED)
        h.service.reverse(request("a", 100)) shouldBe ReversalOutcome.Rejected(RejectionReason.REFUSED)
        h.ledger.balance(charge).available shouldBe charge.amount
    }

    test("an exception from the gateway leaves the amount reserved") {
        val h = harness { processor ->
            object : ReversalGateway by processor {
                override fun void(command: ReversalCommand): ReversalResult = error("adapter bug")
            }
        }

        runCatching { h.service.reverse(request("cancel")) }.isFailure shouldBe true
        h.ledger.balance(charge).pending shouldBe charge.amount
    }

    test("keys too long to suffix still give distinct processor keys") {
        val long = IdempotencyKey("k".repeat(IdempotencyKey.MAX_LENGTH))
        val other = IdempotencyKey("k".repeat(IdempotencyKey.MAX_LENGTH - 1) + "x")

        val keys = listOf(long, other).flatMap { key ->
            ReversalType.entries.map { RefundService.processorKey(key, it) }
        }

        keys.toSet().size shouldBe 4
    }

    test("however responses are lost, concurrent partial refunds end up exact") {
        val pool = Executors.newFixedThreadPool(8)
        try {
            val refunds = Arb.list(Arb.pair(Arb.long(1L..4_000L), Arb.enum<Fault>()), 2..8)
            checkAll(300, refunds) { plan ->
                val h = harness()
                h.processor.settle(chargeId)
                plan.forEach { (_, fault) -> fault.script(h.processor) }
                val requests = plan.mapIndexed { i, (minor, _) -> request("r$i", minor) }
                val start = CountDownLatch(1)
                val futures = requests.map {
                    pool.submit(
                        Callable {
                            start.await()
                            h.service.reverse(it)
                        },
                    )
                }
                start.countDown()
                val first = futures.map { it.get() }

                // Retry whatever was left open, as a caller would, once the leases have run out. A refused request may
                // have left its scripted fault unused, so a retry can lose its response too.
                var final = first
                repeat(plan.size) {
                    h.clock.advance(lease)
                    final = requests.zip(final).map { (request, outcome) ->
                        if (outcome is ReversalOutcome.Unresolved) h.service.reverse(request) else outcome
                    }
                }

                val succeeded = final.filterIsInstance<ReversalOutcome.Succeeded>()
                    .sumOf { it.record.amount.amountMinor }
                h.processor.reversed(chargeId) shouldBe usd(succeeded)
                h.ledger.balance(charge).reversed shouldBe usd(succeeded)
                h.ledger.balance(charge).pending shouldBe usd(0)
                h.ledger.balance(charge).available.isNegative shouldBe false
            }
        } finally {
            pool.shutdownNow()
        }
    }
})

private class Harness(
    val processor: MockReversalProcessor,
    val ledger: InMemoryRefundLedger,
    val clock: MutableClock,
    val service: RefundService,
)

private enum class Fault {
    NONE,
    LOST_AFTER_PROCESSING,
    LOST_BEFORE_PROCESSING,
    ;

    fun script(processor: MockReversalProcessor) {
        when (this) {
            NONE -> Unit
            LOST_AFTER_PROCESSING -> processor.failNext(FailureReason.TIMEOUT, processed = true)
            LOST_BEFORE_PROCESSING -> processor.failNext(FailureReason.NETWORK_ERROR)
        }
    }
}

/** Claims every charge has settled, on top of a processor that does not know it. */
private class SettledElsewhere(processor: MockReversalProcessor) : ReversalGateway by processor {
    override fun settlementStatus(chargeId: String): SettlementStatus = SettlementStatus.SETTLED
}

private fun usd(minor: Long): Money = Money(minor, Currency.USD)
