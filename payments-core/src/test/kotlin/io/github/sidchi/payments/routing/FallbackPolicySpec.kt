package io.github.sidchi.payments.routing

import io.github.sidchi.payments.domain.DeclineReason
import io.github.sidchi.payments.domain.FailureReason
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.domain.RecoveryAction
import io.github.sidchi.payments.retry.approve
import io.github.sidchi.payments.retry.decline
import io.github.sidchi.payments.retry.fail
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

class FallbackPolicySpec : FunSpec({
    val key = IdempotencyKey("sub_synthetic_1:renewal:2026-12")
    val policy = FallbackPolicy()

    test("cascades on failures that were rejected before processing") {
        policy.shouldCascade(fail(FailureReason.PROCESSOR_UNAVAILABLE)(key)) shouldBe true
        policy.shouldCascade(fail(FailureReason.RATE_LIMITED)(key)) shouldBe true
    }

    test("never cascades on unknown outcomes or invalid requests by default") {
        policy.shouldCascade(fail(FailureReason.TIMEOUT)(key)) shouldBe false
        policy.shouldCascade(fail(FailureReason.NETWORK_ERROR)(key)) shouldBe false
        policy.shouldCascade(fail(FailureReason.INVALID_REQUEST)(key)) shouldBe false
    }

    test("cascades on declines about the path to the issuer, not about the account") {
        policy.shouldCascade(decline(DeclineReason.IssuerUnavailable)(key)) shouldBe true
        policy.shouldCascade(decline(DeclineReason.ProcessingError)(key)) shouldBe true
        policy.shouldCascade(decline(DeclineReason.InsufficientFunds)(key)) shouldBe false
        policy.shouldCascade(decline(DeclineReason.DoNotHonor)(key)) shouldBe false
        policy.shouldCascade(decline(DeclineReason.AuthenticationRequired)(key)) shouldBe false
    }

    test("never cascades on approvals or hard declines") {
        policy.shouldCascade(approve(key)) shouldBe false
        DeclineReason.Hard::class.sealedSubclasses.mapNotNull { it.objectInstance }.forEach {
            policy.shouldCascade(decline(it)(key)) shouldBe false
        }
    }

    test("refuses to cascade on any failure whose outcome is unknown") {
        FailureReason.entries.filterNot { it.outcomeKnown }.forEach { reason ->
            val error = shouldThrow<IllegalArgumentException> { FallbackPolicy(cascadeOnFailures = setOf(reason)) }
            error.message shouldContain "charging the customer twice"
        }
    }

    test("refuses to cascade on soft declines that need the customer") {
        shouldThrow<IllegalArgumentException> {
            FallbackPolicy(cascadeOnDeclines = setOf(DeclineReason.AuthenticationRequired))
        }
    }

    test("every retryable soft decline may be configured to cascade") {
        val retryable = DeclineReason.Soft::class.sealedSubclasses
            .mapNotNull { it.objectInstance }
            .filter { it.recoveryAction == RecoveryAction.RETRY_LATER }
            .toSet()
        val everything = FallbackPolicy(cascadeOnDeclines = retryable)
        retryable.forEach { everything.shouldCascade(decline(it)(key)) shouldBe true }
    }

    test("needs at least one processor per charge") {
        shouldThrow<IllegalArgumentException> { FallbackPolicy(maxProcessorsAttempted = 0) }
    }

    test("the failover-only preset never cascades") {
        listOf(
            fail(FailureReason.PROCESSOR_UNAVAILABLE)(key),
            decline(DeclineReason.IssuerUnavailable)(key),
        ).forEach { FallbackPolicy.FAILOVER_ONLY.shouldCascade(it) shouldBe false }
    }
})
