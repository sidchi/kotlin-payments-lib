package io.github.sidchi.payments.routing.testing

import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.routing.RoutePins
import io.kotest.core.factory.TestFactory
import io.kotest.core.spec.style.funSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * Behaviour every [RoutePins] must have. Include it from a spec with a factory that returns an **empty** instance on
 * every call:
 *
 * ```kotlin
 * class MyPinsSpec : FunSpec({ include(routePinsContract { MyPins() }) })
 * ```
 */
public fun routePinsContract(newPins: () -> RoutePins): TestFactory = funSpec {
    val key = IdempotencyKey("sub_synthetic_1:renewal:2026-12")
    val meridian = ProcessorId("meridian")
    val tessera = ProcessorId("tessera")

    test("a key nobody pinned may be routed freely") {
        newPins().pinnedTo(key).shouldBeNull()
    }

    test("a pin is returned until it is removed") {
        val pins = newPins()
        pins.pin(key, meridian)

        pins.pinnedTo(key) shouldBe meridian
        pins.pinnedTo(key) shouldBe meridian

        pins.unpin(key)
        pins.pinnedTo(key).shouldBeNull()
    }

    test("pinning again replaces the earlier pin") {
        val pins = newPins()
        pins.pin(key, meridian)
        pins.pin(key, tessera)

        pins.pinnedTo(key) shouldBe tessera
    }

    test("unpinning a key that is not pinned is a no-op") {
        val pins = newPins()
        pins.unpin(key)
        pins.pin(key, meridian)
        pins.unpin(IdempotencyKey("another-key"))

        pins.pinnedTo(key) shouldBe meridian
    }

    test("keys are pinned independently") {
        val pins = newPins()
        val other = IdempotencyKey("sub_synthetic_2:renewal:2026-12")
        pins.pin(key, meridian)
        pins.pin(other, tessera)
        pins.unpin(key)

        pins.pinnedTo(key).shouldBeNull()
        pins.pinnedTo(other) shouldBe tessera
    }

    test("keys at the maximum length are stored and found exactly") {
        val pins = newPins()
        val longKey = IdempotencyKey("k".repeat(255))
        pins.pin(longKey, meridian)

        pins.pinnedTo(longKey) shouldBe meridian
        pins.pinnedTo(IdempotencyKey("k".repeat(254))).shouldBeNull()
    }

    test("concurrent pins of one key leave exactly one of the pinned processors") {
        val threads = 12
        val candidates = List(threads) { ProcessorId("processor-$it") }
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(50) { round ->
                val pins = newPins()
                val roundKey = IdempotencyKey("${key.value}:$round")
                val start = CountDownLatch(1)
                val futures = candidates.map { candidate ->
                    pool.submit(
                        Callable {
                            start.await()
                            pins.pin(roundKey, candidate)
                        },
                    )
                }
                start.countDown()
                futures.forEach { it.get() }

                candidates shouldContain pins.pinnedTo(roundKey)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    test("concurrent pin and unpin never fail and never invent a processor") {
        val pins = newPins()
        val pool = Executors.newFixedThreadPool(8)
        try {
            val start = CountDownLatch(1)
            val futures = List(8) { n ->
                pool.submit(
                    Callable {
                        start.await()
                        repeat(100) {
                            if (n % 2 == 0) pins.pin(key, meridian) else pins.unpin(key)
                            val seen = pins.pinnedTo(key)
                            (seen == null || seen == meridian) shouldBe true
                        }
                    },
                )
            }
            start.countDown()
            futures.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }
}
