package io.github.sidchi.payments.observability

import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.gateway.GatewayCapabilities
import io.github.sidchi.payments.gateway.PaymentGateway
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.gateway.SuspendPaymentGateway
import io.github.sidchi.payments.idempotency.testing.SampleCharges
import io.github.sidchi.payments.retry.approve
import io.github.sidchi.payments.retry.unavailable
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlin.time.toJavaDuration

/** Answers [charge] with [answer] and [lookup] with [recorded], advancing [time] by [latency] per call. */
private class SlowGateway(
    private val time: TestTimeSource,
    private val latency: kotlin.time.Duration,
    private val answer: (IdempotencyKey) -> ChargeResult,
    private val recorded: ChargeResult? = null,
) : PaymentGateway {
    override val processorId: ProcessorId = ProcessorId("meridian-us")
    override val capabilities: GatewayCapabilities = GatewayCapabilities.all()

    override fun charge(request: ChargeRequest): ChargeResult {
        time += latency
        return answer(request.idempotencyKey)
    }

    override fun lookup(idempotencyKey: IdempotencyKey): ChargeResult? {
        time += latency
        return recorded
    }
}

private class SlowSuspendGateway(private val blocking: SlowGateway) : SuspendPaymentGateway {
    override val processorId: ProcessorId get() = blocking.processorId
    override val capabilities: GatewayCapabilities get() = blocking.capabilities

    override suspend fun charge(request: ChargeRequest): ChargeResult = blocking.charge(request)

    override suspend fun lookup(idempotencyKey: IdempotencyKey): ChargeResult? = blocking.lookup(idempotencyKey)
}

class ObservedGatewaysSpec : FunSpec({
    val request = SampleCharges.request()
    val key = request.idempotencyKey

    test("a charge is timed and reported with its result") {
        val time = TestTimeSource()
        val recorder = RecordingObserver()
        val gateway = SlowGateway(time, 180.milliseconds, approve).observed(recorder, time)

        val result = gateway.charge(request)

        recorder.events shouldContainExactly listOf(
            PaymentEvent.GatewayCall(
                ProcessorId("meridian-us"),
                GatewayOperation.CHARGE,
                key,
                result,
                180.milliseconds.toJavaDuration(),
            ),
        )
    }

    test("a lookup that finds nothing is reported with a null result") {
        val time = TestTimeSource()
        val recorder = RecordingObserver()
        val gateway = SlowGateway(time, 40.milliseconds, approve).observed(recorder, time)

        gateway.lookup(key) shouldBe null

        val call = recorder.eventsOf<PaymentEvent.GatewayCall>().single()
        call.operation shouldBe GatewayOperation.LOOKUP
        call.result shouldBe null
        call.latency shouldBe 40.milliseconds.toJavaDuration()
    }

    test("the decorator keeps the delegate's identity and capabilities") {
        val delegate = SlowGateway(TestTimeSource(), 1.milliseconds, approve)
        val gateway = delegate.observed(PaymentObserver.NONE)

        gateway.processorId shouldBe delegate.processorId
        gateway.capabilities shouldBe delegate.capabilities
    }

    test("a broken observer never changes the result") {
        val gateway = SlowGateway(TestTimeSource(), 1.milliseconds, unavailable)
            .observed(PaymentObserver { error("metrics backend down") })

        gateway.charge(request) shouldBe unavailable(key)
    }

    test("a gateway that throws propagates without an event") {
        val recorder = RecordingObserver()
        val gateway = SlowGateway(TestTimeSource(), 1.milliseconds, { error("adapter bug") }).observed(recorder)

        shouldThrow<IllegalStateException> { gateway.charge(request) }
        recorder.events.shouldBeEmpty()
    }

    test("suspending gateways are observed the same way") {
        val time = TestTimeSource()
        val recorder = RecordingObserver()
        val gateway = SlowSuspendGateway(SlowGateway(time, 250.milliseconds, approve, recorded = approve(key)))
            .observed(recorder, time)

        gateway.charge(request)
        gateway.lookup(key)

        recorder.eventsOf<PaymentEvent.GatewayCall>().map { it.operation to it.latency } shouldContainExactly listOf(
            GatewayOperation.CHARGE to 250.milliseconds.toJavaDuration(),
            GatewayOperation.LOOKUP to 250.milliseconds.toJavaDuration(),
        )
    }
})
