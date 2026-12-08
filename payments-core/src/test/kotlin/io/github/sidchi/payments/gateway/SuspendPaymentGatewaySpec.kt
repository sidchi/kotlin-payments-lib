package io.github.sidchi.payments.gateway

import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.idempotency.testing.SampleCharges
import io.github.sidchi.payments.retry.approve
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/** A gateway whose calls block until [release] opens, so a test can cancel the caller mid-call. */
private class LatchedGateway : PaymentGateway {
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
    val completedCharges = AtomicInteger()

    override val processorId: ProcessorId = ProcessorId("tessera-eu")
    override val capabilities: GatewayCapabilities = GatewayCapabilities.all()

    override fun charge(request: ChargeRequest): ChargeResult {
        started.countDown()
        release.await()
        completedCharges.incrementAndGet()
        return approve(request.idempotencyKey)
    }

    override fun lookup(idempotencyKey: IdempotencyKey): ChargeResult? {
        started.countDown()
        release.await()
        return null
    }
}

private suspend fun CountDownLatch.awaitOrFail() {
    val opened = withContext(Dispatchers.IO) { await(5, TimeUnit.SECONDS) }
    check(opened) { "Latch did not open" }
}

class SuspendPaymentGatewaySpec : FunSpec({
    val request = SampleCharges.request()

    test("the adapter keeps the blocking gateway's identity and capabilities") {
        val blocking = LatchedGateway()
        val suspending = blocking.asSuspending()

        suspending.processorId shouldBe blocking.processorId
        suspending.capabilities shouldBe blocking.capabilities
    }

    test("an in-flight charge finishes and returns its result even when the caller is cancelled") {
        val blocking = LatchedGateway()
        var received: ChargeResult? = null

        coroutineScope {
            val caller = launch(Dispatchers.Default) { received = blocking.asSuspending().charge(request) }
            blocking.started.awaitOrFail()
            caller.cancel()
            blocking.release.countDown()
            withTimeout(5.seconds) { caller.join() }

            caller.isCancelled shouldBe true
        }
        blocking.completedCharges.get() shouldBe 1
        received.shouldBeInstanceOf<ChargeResult.Approved>()
    }

    test("a lookup is interrupted when its caller is cancelled") {
        val blocking = LatchedGateway()

        coroutineScope {
            val caller = launch(Dispatchers.Default) { blocking.asSuspending().lookup(request.idempotencyKey) }
            blocking.started.awaitOrFail()
            caller.cancel()
            // Never released: only the interrupt can unblock the lookup.
            withTimeout(5.seconds) { caller.join() }

            caller.isCancelled shouldBe true
        }
    }
})
