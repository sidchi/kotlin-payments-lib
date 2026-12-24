package io.github.sidchi.payments.routing

import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.routing.testing.routePinsContract
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class InMemoryRoutePinsSpec : FunSpec({
    include(routePinsContract { InMemoryRoutePins() })

    test("size counts the keys currently pinned") {
        val pins = InMemoryRoutePins()
        pins.pin(IdempotencyKey("a"), ProcessorId("meridian"))
        pins.pin(IdempotencyKey("a"), ProcessorId("tessera"))
        pins.pin(IdempotencyKey("b"), ProcessorId("tessera"))
        pins.unpin(IdempotencyKey("b"))

        pins.size shouldBe 1
    }
})
