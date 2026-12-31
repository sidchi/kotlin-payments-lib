package io.github.sidchi.payments.webhook

import io.github.sidchi.payments.idempotency.InMemoryIdempotencyStore
import io.github.sidchi.payments.idempotency.testing.resolvableStoreContract
import io.github.sidchi.payments.webhook.testing.webhookEventStoreContract
import io.kotest.core.spec.style.FunSpec

class InMemoryWebhookStoresSpec : FunSpec({
    include(resolvableStoreContract { clock -> InMemoryIdempotencyStore(clock) })
    include(webhookEventStoreContract { InMemoryWebhookEventStore() })
})
