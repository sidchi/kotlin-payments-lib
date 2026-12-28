package io.github.sidchi.payments.webhook

import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.gateway.mock.MeridianDialect
import io.github.sidchi.payments.gateway.mock.MockWebhookCodec
import io.github.sidchi.payments.idempotency.AcquireResult
import io.github.sidchi.payments.idempotency.IdempotencyRecord
import io.github.sidchi.payments.idempotency.InMemoryIdempotencyStore
import io.github.sidchi.payments.idempotency.RequestFingerprint
import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.github.sidchi.payments.idempotency.testing.SampleCharges
import io.github.sidchi.payments.routing.InMemoryRoutePins
import io.github.sidchi.payments.routing.RoutePins
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Duration

private val KEY = IdempotencyKey("sub_synthetic_1:renewal:2026-12")
private val MERIDIAN = ProcessorId("meridian")
private val TESSERA = ProcessorId("tessera")
private val SECRET = WebhookSecret("test", "whsec_synthetic_test_222222222")
private val CODEC = MockWebhookCodec(MeridianDialect)

// Webhooks carry no settlement conversion, so the sample approval is trimmed to what goes over the wire.
private val APPROVED = SampleCharges.approved(KEY).copy(settlementConversion = null)
private val DECLINED = SampleCharges.declined(KEY)

private class Fixture(val pins: RoutePins? = InMemoryRoutePins()) {
    val clock = MutableClock()
    val store = InMemoryIdempotencyStore(clock)
    val events = InMemoryWebhookEventStore()
    private val endpoint = WebhookEndpoint(WebhookVerifier(listOf(SECRET), clock), CODEC)
    val handler = WebhookHandler(mapOf(MERIDIAN to endpoint, TESSERA to endpoint), store, pins, events, clock)

    /** Puts the key in progress, as the executor does before calling the processor. */
    fun open() {
        store.tryAcquire(KEY, RequestFingerprint.of(SampleCharges.request()), Duration.ofSeconds(30))
            .shouldBeInstanceOf<AcquireResult.Acquired>()
    }

    fun completeAs(result: ChargeResult) {
        open()
        store.resolve(KEY, result)
    }

    fun deliver(body: ByteArray, from: ProcessorId = MERIDIAN): WebhookOutcome =
        handler.handle(from, WebhookSigner(listOf(SECRET), clock).header(body), body)

    fun deliver(result: ChargeResult, eventId: String = "evt_1", from: ProcessorId = MERIDIAN): WebhookOutcome =
        deliver(CODEC.encode(decided(result, eventId)), from)

    fun decided(result: ChargeResult, eventId: String = "evt_1") =
        ProcessorEvent.Decided(eventId, clock.instant(), result)

    fun stored(): ChargeResult? = (store.find(KEY) as? IdempotencyRecord.Completed)?.result
}

class WebhookHandlerSpec : FunSpec({
    test("an approval resolves an open key and removes the sender's pin") {
        val f = Fixture()
        f.open()
        f.pins?.pin(KEY, MERIDIAN)

        f.deliver(APPROVED) shouldBe WebhookOutcome.Resolved(f.decided(APPROVED))

        f.stored() shouldBe APPROVED
        f.pins?.pinnedTo(KEY).shouldBeNull()
    }

    test("a decline resolves a key pinned to the sender") {
        val f = Fixture()
        f.open()
        f.pins?.pin(KEY, MERIDIAN)

        f.deliver(DECLINED).shouldBeInstanceOf<WebhookOutcome.Resolved>()

        f.stored().shouldBeInstanceOf<ChargeResult.Declined>().decline.reason shouldBe DECLINED.decline.reason
        f.pins?.pinnedTo(KEY).shouldBeNull()
    }

    test("a decline for an unpinned open key is deferred, and applied once the sender is pinned") {
        val f = Fixture()
        f.open()

        val first = f.deliver(DECLINED)
        first.shouldBeInstanceOf<WebhookOutcome.Deferred>()
        first.acknowledge shouldBe false
        f.stored().shouldBeNull()
        f.events.isProcessed(MERIDIAN, "evt_1") shouldBe false

        f.pins?.pin(KEY, MERIDIAN)
        f.deliver(DECLINED).shouldBeInstanceOf<WebhookOutcome.Resolved>()
    }

    test("a decline from one processor leaves a key pinned to another open") {
        val f = Fixture()
        f.open()
        f.pins?.pin(KEY, TESSERA)

        f.deliver(DECLINED).shouldBeInstanceOf<WebhookOutcome.AlreadyKnown>()

        f.stored().shouldBeNull()
        f.pins?.pinnedTo(KEY) shouldBe TESSERA
    }

    test("without a router a decline resolves immediately") {
        val f = Fixture(pins = null)
        f.open()
        f.deliver(DECLINED).shouldBeInstanceOf<WebhookOutcome.Resolved>()
    }

    test("an approval while another processor is unresolved is recorded and flagged, keeping the pin") {
        val f = Fixture()
        f.open()
        f.pins?.pin(KEY, TESSERA)

        f.deliver(APPROVED).shouldBeInstanceOf<WebhookOutcome.Conflict>().kind shouldBe
            ConflictKind.UNRESOLVED_ELSEWHERE

        f.stored() shouldBe APPROVED
        f.pins?.pinnedTo(KEY) shouldBe TESSERA
    }

    test("a redelivered event is a duplicate") {
        val f = Fixture()
        f.open()
        f.deliver(APPROVED)
        f.deliver(APPROVED) shouldBe WebhookOutcome.Duplicate
    }

    test("the same decision under a new event id changes nothing and finishes a missed unpin") {
        val f = Fixture()
        f.completeAs(APPROVED)
        f.pins?.pin(KEY, MERIDIAN)

        f.deliver(APPROVED, eventId = "evt_2").shouldBeInstanceOf<WebhookOutcome.AlreadyKnown>()
        f.pins?.pinnedTo(KEY).shouldBeNull()
    }

    test("a late decline from another attempt does not disturb an approval") {
        val f = Fixture()
        f.completeAs(APPROVED)
        val other = DECLINED.copy(chargeId = "ch_synthetic_other")

        f.deliver(other).shouldBeInstanceOf<WebhookOutcome.AlreadyKnown>()
        f.stored() shouldBe APPROVED
    }

    test("contradictions are reported and never overwrite the record") {
        val secondApproval = APPROVED.copy(chargeId = "ch_synthetic_other")
        val sameChargeDeclined = DECLINED.copy(chargeId = APPROVED.chargeId)
        listOf(
            Triple(APPROVED, secondApproval, ConflictKind.DOUBLE_APPROVAL),
            Triple(DECLINED, APPROVED, ConflictKind.APPROVED_AFTER_FAILURE),
            Triple(APPROVED, sameChargeDeclined, ConflictKind.CONTRADICTORY_DECISION),
        ).forEach { (onRecord, reported, kind) ->
            val f = Fixture()
            f.completeAs(onRecord)

            val outcome = f.deliver(reported).shouldBeInstanceOf<WebhookOutcome.Conflict>()

            outcome.kind shouldBe kind
            outcome.stored shouldBe onRecord
            outcome.acknowledge shouldBe true
            f.stored() shouldBe onRecord
        }
    }

    test("an approval for a key the store doesn't know keeps the pin, a decline drops it") {
        val f = Fixture()
        f.pins?.pin(KEY, MERIDIAN)

        f.deliver(APPROVED).shouldBeInstanceOf<WebhookOutcome.Unmatched>()
        f.pins?.pinnedTo(KEY) shouldBe MERIDIAN

        f.deliver(DECLINED, eventId = "evt_2").shouldBeInstanceOf<WebhookOutcome.Unmatched>()
        f.pins?.pinnedTo(KEY).shouldBeNull()
        f.store.find(KEY).shouldBeNull()
    }

    test("pending and unsupported events are acknowledged and change nothing") {
        val f = Fixture()
        f.open()
        val pending = CODEC.encode(ProcessorEvent.Pending("evt_p", f.clock.instant(), KEY))

        f.deliver(pending) shouldBe WebhookOutcome.Ignored
        f.deliver("type=payout.paid".toByteArray()) shouldBe WebhookOutcome.Ignored
        f.stored().shouldBeNull()
    }

    test("a pending event arriving after the decision changes nothing") {
        val f = Fixture()
        f.open()
        f.deliver(APPROVED)

        f.deliver(CODEC.encode(ProcessorEvent.Pending("evt_p", f.clock.instant(), KEY)))

        f.stored() shouldBe APPROVED
    }

    test("unauthenticated and unreadable deliveries are rejected before anything changes") {
        val f = Fixture()
        f.open()
        val body = CODEC.encode(f.decided(APPROVED))
        val header = WebhookSigner(listOf(SECRET), f.clock).header(body)
        fun rejected(reason: WebhookRejection) = WebhookOutcome.Rejected(reason)

        f.handler.handle(ProcessorId("unknown"), header, body) shouldBe
            rejected(WebhookRejection.UNKNOWN_PROCESSOR)
        f.handler.handle(MERIDIAN, null, body) shouldBe rejected(WebhookRejection.MALFORMED_HEADER)
        f.handler.handle(MERIDIAN, header, body + 'x'.code.toByte()) shouldBe
            rejected(WebhookRejection.BAD_SIGNATURE)
        listOf("no-equals-sign", "type=charge.approved", "type=%zz").forEach {
            f.deliver(it.toByteArray()) shouldBe rejected(WebhookRejection.MALFORMED_PAYLOAD)
        }
        f.clock.advance(Duration.ofMinutes(6))
        f.handler.handle(MERIDIAN, header, body) shouldBe rejected(WebhookRejection.OUTSIDE_TOLERANCE)

        f.stored().shouldBeNull()
    }
})
