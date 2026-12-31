package io.github.sidchi.payments.idempotency.postgres

import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.github.sidchi.payments.webhook.testing.webhookEventStoreContract
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.postgresql.ds.PGSimpleDataSource
import javax.sql.DataSource

@EnabledIf(PostgresConfigured::class)
class PostgresWebhookEventStoreSpec : FunSpec({
    fun newDataSource(): DataSource = PGSimpleDataSource().apply { setURL(PostgresConfigured.url()) }

    val dataSource = newDataSource()
    PostgresWebhookSchema.create(dataSource)
    PostgresWebhookSchema.create(dataSource) // the DDL is idempotent

    fun truncate() = dataSource.connection.use { c ->
        c.createStatement().use { it.execute("TRUNCATE payment_webhook_events") }
    }

    include(webhookEventStoreContract { truncate().let { PostgresWebhookEventStore(dataSource) } })

    test("an event processed by one instance is a duplicate to another") {
        truncate()
        val meridian = ProcessorId("meridian")
        PostgresWebhookEventStore(newDataSource()).markProcessed(meridian, "evt_1", MutableClock.DEFAULT_START)

        PostgresWebhookEventStore(newDataSource()).isProcessed(meridian, "evt_1") shouldBe true
    }
})
