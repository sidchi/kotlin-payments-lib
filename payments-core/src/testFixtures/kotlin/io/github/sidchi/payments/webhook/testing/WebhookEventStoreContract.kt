package io.github.sidchi.payments.webhook.testing

import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.github.sidchi.payments.webhook.ProcessorEvent
import io.github.sidchi.payments.webhook.WebhookEventStore
import io.kotest.core.factory.TestFactory
import io.kotest.core.spec.style.funSpec
import io.kotest.matchers.shouldBe
import java.time.Duration

/** Behaviour every [WebhookEventStore] must have. Include it with a factory that returns an **empty** store. */
public fun webhookEventStoreContract(newStore: () -> WebhookEventStore): TestFactory = funSpec {
    val meridian = ProcessorId("meridian")
    val tessera = ProcessorId("tessera")
    val start = MutableClock.DEFAULT_START

    test("an event is unprocessed until it is marked") {
        val store = newStore()
        store.isProcessed(meridian, "evt_1") shouldBe false
        store.markProcessed(meridian, "evt_1", start)
        store.isProcessed(meridian, "evt_1") shouldBe true
    }

    test("event ids are scoped to their processor") {
        val store = newStore()
        store.markProcessed(meridian, "evt_1", start)
        store.isProcessed(tessera, "evt_1") shouldBe false
    }

    test("ids at the maximum length are stored exactly") {
        val store = newStore()
        val long = "e".repeat(ProcessorEvent.MAX_EVENT_ID_LENGTH)
        store.markProcessed(meridian, long, start)
        store.isProcessed(meridian, long) shouldBe true
        store.isProcessed(meridian, long.dropLast(1)) shouldBe false
    }

    test("marking again keeps the first time, and purge removes only older records") {
        val store = newStore()
        store.markProcessed(meridian, "old", start)
        store.markProcessed(meridian, "old", start.plus(Duration.ofDays(10)))
        store.markProcessed(meridian, "new", start.plus(Duration.ofDays(10)))

        store.purgeProcessedBefore(start.plus(Duration.ofDays(1))) shouldBe 1

        store.isProcessed(meridian, "old") shouldBe false
        store.isProcessed(meridian, "new") shouldBe true
    }
}
