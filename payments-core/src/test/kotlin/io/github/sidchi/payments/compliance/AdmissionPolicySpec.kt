package io.github.sidchi.payments.compliance

import io.github.sidchi.payments.domain.DeclineReason
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.Duration
import java.time.Instant

class AdmissionPolicySpec : FunSpec({
    val t0 = Instant.parse("2026-12-01T00:00:00Z")
    val day = Duration.ofDays(1)

    test("a lock wins over every limit") {
        val admission = AdmissionPolicy.decide(DeclineReason.StolenCard, emptyList(), listOf(AttemptLimit(3, day)), t0)

        admission shouldBe Admission.Locked(DeclineReason.StolenCard)
    }

    test("the horizon is the longest window back from now") {
        val limits = listOf(AttemptLimit(2, Duration.ofHours(1)), AttemptLimit(3, day))

        AdmissionPolicy.horizon(limits, t0) shouldBe t0.minus(day)
    }

    test("retryAt is when the oldest attempt in the binding window ages out") {
        val times = listOf(t0, t0.plusSeconds(60), t0.plusSeconds(120))

        AdmissionPolicy.decide(null, times, listOf(AttemptLimit(3, day)), t0.plusSeconds(300)) shouldBe
            Admission.LimitReached(t0.plus(day))
    }
})
