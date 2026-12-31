package io.github.sidchi.payments.webhook

import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.gateway.mock.MeridianDialect
import io.github.sidchi.payments.gateway.mock.MockProcessor
import io.github.sidchi.payments.gateway.mock.MockTokens
import io.github.sidchi.payments.gateway.mock.MockWebhookCodec
import io.github.sidchi.payments.gateway.mock.TesseraDialect
import io.github.sidchi.payments.idempotency.IdempotentChargeExecutor
import io.github.sidchi.payments.idempotency.IdempotentOutcome
import io.github.sidchi.payments.idempotency.InMemoryIdempotencyStore
import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.github.sidchi.payments.idempotency.testing.SampleCharges
import io.github.sidchi.payments.routing.InMemoryRoutePins
import io.github.sidchi.payments.routing.ProcessorRouter
import io.github.sidchi.payments.time.Sleeper
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class WebhookResolutionIntegrationSpec : FunSpec({
    test("a charge that timed out is resolved by its webhook, and the retry never reaches a processor") {
        val clock = MutableClock()
        val meridian = MockProcessor(ProcessorId("meridian"), MeridianDialect, sleeper = Sleeper.NONE)
        val tessera = MockProcessor(ProcessorId("tessera"), TesseraDialect, sleeper = Sleeper.NONE)
        val pins = InMemoryRoutePins()
        val router = ProcessorRouter(listOf(meridian, tessera), pins = pins)
        val store = InMemoryIdempotencyStore(clock)
        val executor = IdempotentChargeExecutor(store)
        val secret = WebhookSecret("test", "whsec_synthetic_test_222222222")
        val codec = MockWebhookCodec(MeridianDialect)
        val handler = WebhookHandler(
            mapOf(meridian.processorId to WebhookEndpoint(WebhookVerifier(listOf(secret), clock), codec)),
            store,
            pins,
            InMemoryWebhookEventStore(),
            clock,
        )
        // The processor creates the charge, but the response is lost.
        val card = SampleCharges.card.copy(token = MockTokens.TIMEOUT_AFTER_PROCESSING)
        val request = SampleCharges.request().copy(paymentMethod = card)

        val first = executor.execute(request) { r, _ -> router.charge(r) }
        first.shouldBeInstanceOf<IdempotentOutcome.Executed>().result.shouldBeInstanceOf<ChargeResult.Failed>()
        pins.pinnedTo(request.idempotencyKey) shouldBe meridian.processorId

        val charged = meridian.lookup(request.idempotencyKey).shouldBeInstanceOf<ChargeResult.Approved>()
        val body = codec.encode(ProcessorEvent.Decided("evt_1", clock.instant(), charged))
        handler.handle(meridian.processorId, WebhookSigner(listOf(secret), clock).header(body), body)
            .shouldBeInstanceOf<WebhookOutcome.Resolved>()

        // The key's lease is still live: without the webhook this call would be told to wait.
        executor.execute(request) { r, _ -> router.charge(r) } shouldBe IdempotentOutcome.Replayed(charged)
        pins.pinnedTo(request.idempotencyKey).shouldBeNull()
        meridian.calls shouldBe 1
        tessera.calls shouldBe 0
    }
})
