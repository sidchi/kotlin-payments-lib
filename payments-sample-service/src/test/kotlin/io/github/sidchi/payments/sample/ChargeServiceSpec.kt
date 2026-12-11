package io.github.sidchi.payments.sample

import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.gateway.PaymentGateway
import io.github.sidchi.payments.gateway.mock.MockProcessors
import io.github.sidchi.payments.idempotency.IdempotentChargeExecutor
import io.github.sidchi.payments.idempotency.IdempotentOutcome
import io.github.sidchi.payments.idempotency.InMemoryIdempotencyStore
import io.github.sidchi.payments.idempotency.testing.SampleCharges
import io.github.sidchi.payments.time.Sleeper
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Holds every charge until [release] is counted down, so a test can act while one is in flight. */
private class GatedGateway(private val delegate: PaymentGateway) : PaymentGateway by delegate {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)

    override fun charge(request: ChargeRequest): ChargeResult {
        entered.countDown()
        check(release.await(5, TimeUnit.SECONDS)) { "test never released the charge" }
        return delegate.charge(request)
    }
}

class ChargeServiceSpec : FunSpec({
    test("a duplicate arriving while the first charge is in flight does not reach the processor") {
        val processor = MockProcessors.meridian(sleeper = Sleeper.NONE)
        val gateway = GatedGateway(processor)
        val service = ChargeService(IdempotentChargeExecutor(InMemoryIdempotencyStore()), gateway)
        val request = SampleCharges.request()

        val first = CompletableFuture.supplyAsync { service.charge(request) }
        gateway.entered.await(5, TimeUnit.SECONDS) shouldBe true
        val duplicate = service.charge(request)
        gateway.release.countDown()

        duplicate.shouldBeInstanceOf<IdempotentOutcome.InProgress>()
        first.get(5, TimeUnit.SECONDS).shouldBeInstanceOf<IdempotentOutcome.Executed>()
        processor.calls shouldBe 1L
    }
})
