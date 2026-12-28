package io.github.sidchi.payments.idempotency.testing

import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.FailureReason
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.idempotency.AcquireResult
import io.github.sidchi.payments.idempotency.IdempotencyLease
import io.github.sidchi.payments.idempotency.IdempotencyRecord
import io.github.sidchi.payments.idempotency.LeaseLostException
import io.github.sidchi.payments.idempotency.RequestFingerprint
import io.github.sidchi.payments.idempotency.Resolution
import io.github.sidchi.payments.idempotency.ResolvableIdempotencyStore
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.factory.TestFactory
import io.kotest.core.spec.style.funSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * What [ResolvableIdempotencyStore.resolve] must do, on top of [idempotencyStoreContract]. Include it with a factory
 * that returns an **empty** store driven by the given clock.
 */
public fun resolvableStoreContract(newStore: (MutableClock) -> ResolvableIdempotencyStore): TestFactory = funSpec {
    val lease = Duration.ofSeconds(30)
    val key = IdempotencyKey("sub_synthetic_1:renewal:2026-12")
    val fingerprint = RequestFingerprint.of(SampleCharges.request(key.value))

    fun ResolvableIdempotencyStore.acquire(): IdempotencyLease =
        tryAcquire(key, fingerprint, lease).shouldBeInstanceOf<AcquireResult.Acquired>().lease

    test("resolving an open key completes it, live lease or not") {
        listOf(Duration.ZERO, lease.multipliedBy(2)).forEach { waited ->
            val clock = MutableClock()
            val store = newStore(clock)
            store.acquire()
            clock.advance(waited)

            store.resolve(key, SampleCharges.approved(key)) shouldBe Resolution.Resolved

            store.tryAcquire(key, fingerprint, lease) shouldBe
                AcquireResult.AlreadyCompleted(SampleCharges.approved(key))
            store.find(key).shouldBeInstanceOf<IdempotencyRecord.Completed>().completedAt shouldBe clock.instant()
        }
    }

    test("the holder whose key was resolved can neither complete nor release it") {
        val store = newStore(MutableClock())
        val held = store.acquire()
        store.resolve(key, SampleCharges.approved(key))

        shouldThrow<LeaseLostException> { store.complete(held, SampleCharges.declined(key)) }
        store.release(held) shouldBe false
        store.find(key).shouldBeInstanceOf<IdempotencyRecord.Completed>().result shouldBe SampleCharges.approved(key)
    }

    test("a completed key is never overwritten") {
        val store = newStore(MutableClock())
        store.complete(store.acquire(), SampleCharges.declined(key))

        store.resolve(key, SampleCharges.approved(key)) shouldBe
            Resolution.AlreadyCompleted(SampleCharges.declined(key))
        store.find(key).shouldBeInstanceOf<IdempotencyRecord.Completed>().result shouldBe SampleCharges.declined(key)
    }

    test("an unknown key is reported and not created") {
        val store = newStore(MutableClock())
        store.resolve(key, SampleCharges.approved(key)) shouldBe Resolution.UnknownKey
        store.find(key).shouldBeNull()
    }

    test("only a decision for the same key can resolve it") {
        val store = newStore(MutableClock())
        store.acquire()
        shouldThrow<IllegalArgumentException> {
            store.resolve(key, SampleCharges.failed(key, FailureReason.TIMEOUT))
        }
        shouldThrow<IllegalArgumentException> {
            store.resolve(key, SampleCharges.approved(IdempotencyKey("another-key")))
        }
        store.find(key).shouldBeInstanceOf<IdempotencyRecord.InProgress>()
    }

    test("concurrent resolvers: exactly one wins and the rest see its result") {
        val threads = 12
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(25) {
                val store = newStore(MutableClock())
                store.acquire()
                val results: List<ChargeResult> = List(threads) { n ->
                    if (n % 2 == 0) SampleCharges.approved(key) else SampleCharges.declined(key)
                }
                val start = CountDownLatch(1)
                val futures = results.map { result ->
                    pool.submit(
                        Callable {
                            start.await()
                            result to store.resolve(key, result)
                        },
                    )
                }
                start.countDown()
                val outcomes = futures.map { it.get() }

                val winner = outcomes.single { it.second == Resolution.Resolved }.first
                outcomes.filter { it.second != Resolution.Resolved }
                    .forEach { it.second shouldBe Resolution.AlreadyCompleted(winner) }
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
