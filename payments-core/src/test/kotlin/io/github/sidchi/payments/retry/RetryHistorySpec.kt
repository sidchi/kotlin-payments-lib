package io.github.sidchi.payments.retry

import io.github.sidchi.payments.domain.DeclineReason
import io.github.sidchi.payments.domain.IdempotencyKey
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldEndWith
import java.time.Instant

class RetryHistorySpec : FunSpec({
    val base = IdempotencyKey("sub_synthetic_1:renewal:2026-12")

    context("RetryKeys") {
        test("generation 0 is the caller's key; later generations append a suffix") {
            RetryKeys.forGeneration(base, 0) shouldBe base
            RetryKeys.forGeneration(base, 1) shouldBe IdempotencyKey("sub_synthetic_1:renewal:2026-12:retry-1")
            RetryKeys.forGeneration(base, 12) shouldBe IdempotencyKey("sub_synthetic_1:renewal:2026-12:retry-12")
        }

        test("keys too long for the suffix are hashed, stay within the limit, and don't collide") {
            val longA = IdempotencyKey("a".repeat(IdempotencyKey.MAX_LENGTH))
            val longB = IdempotencyKey("a".repeat(IdempotencyKey.MAX_LENGTH - 1) + "b")
            val derivedA = RetryKeys.forGeneration(longA, 3)
            derivedA.value.length shouldBeLessThanOrEqualTo IdempotencyKey.MAX_LENGTH
            derivedA.value shouldEndWith ":retry-3"
            derivedA shouldBe RetryKeys.forGeneration(longA, 3)
            derivedA shouldNotBe RetryKeys.forGeneration(longB, 3)
        }

        test("rejects negative generations") {
            shouldThrow<IllegalArgumentException> { RetryKeys.forGeneration(base, -1) }
        }
    }

    context("RetryHistory") {
        test("a failure keeps the key; a decline moves to the next one") {
            val afterFailure = runOf(unavailable)
            afterFailure.nextKey shouldBe base

            val afterDecline = runOf(unavailable, decline(DeclineReason.InsufficientFunds))
            afterDecline.attempts.map { it.idempotencyKey } shouldBe listOf(base, base)
            afterDecline.nextKey shouldBe RetryKeys.forGeneration(base, 1)
        }

        test("counts consecutive failures since the last issuer answer") {
            runOf(unavailable, unavailable).consecutiveFailures shouldBe 2
            runOf(unavailable, decline(DeclineReason.DoNotHonor), timedOut).consecutiveFailures shouldBe 1
            runOf(approve).consecutiveFailures shouldBe 0
        }

        test("counts declines per reason") {
            val history = runOf(
                decline(DeclineReason.InsufficientFunds),
                decline(DeclineReason.DoNotHonor),
                decline(DeclineReason.InsufficientFunds),
            )
            history.declines shouldBe 3
            history.declinesFor(DeclineReason.InsufficientFunds) shouldBe 2
            history.declinesFor(DeclineReason.ExceedsLimit) shouldBe 0
        }

        test("needs a lookup only after an unknown outcome") {
            runOf(timedOut).needsLookup shouldBe true
            runOf(unavailable).needsLookup shouldBe false
            runOf().needsLookup shouldBe false
        }

        test("rejects attempts out of order or with mismatched keys") {
            val attempt = runOf(approve).attempts.single()
            shouldThrow<IllegalArgumentException> { RetryHistory(base, listOf(attempt.copy(number = 2))) }
            shouldThrow<IllegalArgumentException> {
                Attempt(1, IdempotencyKey("other"), Instant.EPOCH, attempt.result)
            }
        }
    }
})
