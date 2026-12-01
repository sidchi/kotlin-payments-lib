package io.github.sidchi.payments.retry

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import java.time.Duration
import kotlin.random.Random

class BackoffSpec : FunSpec({
    val ms = Duration::ofMillis

    context("ExponentialBackoff") {
        val backoff = ExponentialBackoff(initial = ms(100), max = ms(1_000), maxRetries = 6, jitter = Jitter.NONE)

        test("doubles from the initial delay and caps at max") {
            (1..6).map { backoff.ceiling(it) } shouldContainExactly
                listOf(ms(100), ms(200), ms(400), ms(800), ms(1_000), ms(1_000))
        }

        test("a huge retry number saturates at max instead of overflowing") {
            backoff.ceiling(10_000) shouldBe ms(1_000)
        }

        test("honors a custom multiplier") {
            val triple = backoff.copy(multiplier = 3.0, max = Duration.ofSeconds(10))
            (1..4).map { triple.ceiling(it) } shouldContainExactly listOf(ms(100), ms(300), ms(900), ms(2_700))
        }

        test("allows exactly maxRetries retries") {
            backoff.delayBefore(6, Random(1)) shouldBe ms(1_000)
            backoff.delayBefore(7, Random(1)).shouldBeNull()
            backoff.copy(maxRetries = 0).delayBefore(1, Random(1)).shouldBeNull()
        }

        test("rejects nonsensical configuration") {
            shouldThrow<IllegalArgumentException> { ExponentialBackoff(Duration.ZERO, ms(1), 1) }
            shouldThrow<IllegalArgumentException> { ExponentialBackoff(ms(10), ms(5), 1) }
            shouldThrow<IllegalArgumentException> { ExponentialBackoff(ms(10), ms(50), -1) }
            shouldThrow<IllegalArgumentException> { ExponentialBackoff(ms(10), ms(50), 1, multiplier = 0.5) }
            shouldThrow<IllegalArgumentException> { backoff.delayBefore(0, Random(1)) }
        }
    }

    context("Jitter") {
        test("FULL stays within [0, d] and EQUAL within [d/2, d]") {
            checkAll(Arb.long(), Arb.int(0..5_000)) { seed, millis ->
                val ceiling = ms(millis.toLong())
                val random = Random(seed)
                Jitter.FULL.apply(ceiling, random).let {
                    it shouldBeGreaterThanOrEqualTo Duration.ZERO
                    it shouldBeLessThanOrEqualTo ceiling
                }
                Jitter.EQUAL.apply(ceiling, random).let {
                    it shouldBeGreaterThanOrEqualTo ceiling.dividedBy(2)
                    it shouldBeLessThanOrEqualTo ceiling
                }
                Jitter.NONE.apply(ceiling, random) shouldBe ceiling
            }
        }

        test("FULL actually spreads delays across the range") {
            val random = Random(42)
            val samples = List(2_000) { Jitter.FULL.apply(ms(1_000), random).toMillis() }
            samples.min() shouldBeLessThanOrEqualTo 50L
            samples.max() shouldBeGreaterThanOrEqualTo 950L
            samples.average() shouldBe (500.0 plusOrMinus 30.0)
        }

        test("the same seed gives the same schedule") {
            val backoff = ExponentialBackoff(ms(100), Duration.ofSeconds(5), maxRetries = 5)
            fun schedule(seed: Long) = Random(seed).let { r -> (1..5).map { backoff.delayBefore(it, r) } }
            schedule(7) shouldBe schedule(7)
        }
    }

    context("FixedSchedule") {
        val days = Duration::ofDays

        test("returns the delays in order, then stops") {
            val schedule = FixedSchedule.of(days(1), days(3), days(5))
            val random = Random(1)
            (1..4).map { schedule.delayBefore(it, random) } shouldBe listOf(days(1), days(3), days(5), null)
        }

        test("adds a bounded random spread") {
            val spread = Duration.ofHours(2)
            val schedule = FixedSchedule.of(days(1), spread = spread)
            checkAll(Arb.long()) { seed ->
                val delay = schedule.delayBefore(1, Random(seed))!!
                delay shouldBeGreaterThanOrEqualTo days(1)
                delay shouldBeLessThanOrEqualTo days(1).plus(spread)
            }
        }

        test("an empty schedule never retries") {
            FixedSchedule(emptyList()).delayBefore(1, Random(1)).shouldBeNull()
            Backoff.NEVER.delayBefore(1, Random(1)).shouldBeNull()
        }

        test("rejects negative delays and spreads") {
            shouldThrow<IllegalArgumentException> { FixedSchedule.of(days(-1)) }
            shouldThrow<IllegalArgumentException> { FixedSchedule.of(days(1), spread = ms(-1)) }
        }
    }
})
