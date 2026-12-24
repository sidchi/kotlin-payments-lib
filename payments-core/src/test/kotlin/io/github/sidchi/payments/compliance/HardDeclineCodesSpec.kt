package io.github.sidchi.payments.compliance

import io.github.sidchi.payments.domain.DeclineReason
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe

class HardDeclineCodesSpec : FunSpec({
    // Reflection over the sealed hierarchy: a new hard reason that is not listed in HardDeclineCodes fails here.
    val hardReasons = DeclineReason.Hard::class.sealedSubclasses.map { checkNotNull(it.objectInstance) }

    test("every hard decline round-trips through its storage name") {
        hardReasons.forEach { reason ->
            HardDeclineCodes.decode(HardDeclineCodes.encode(reason)) shouldBe reason
        }
    }

    test("storage names are distinct") {
        hardReasons.map { HardDeclineCodes.encode(it) }.toSet() shouldHaveSize hardReasons.size
    }

    test("a code from a newer version fails closed as Unknown") {
        HardDeclineCodes.decode("some_future_reason") shouldBe DeclineReason.Unknown
    }
})
