package io.github.sidchi.payments.idempotency.postgres

import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.webhook.WebhookEventStore
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import javax.sql.DataSource

/**
 * [WebhookEventStore] backed by the `payment_webhook_events` table (see [PostgresWebhookSchema]), so a redelivery is
 * recognised whichever instance receives it. Every operation is a single auto-committed statement.
 */
public class PostgresWebhookEventStore(
    private val dataSource: DataSource,
) : WebhookEventStore {
    override fun isProcessed(processorId: ProcessorId, eventId: String): Boolean =
        dataSource.connection.use { connection ->
            connection.prepareStatement(SELECT_SQL).use { st ->
                st.setString(1, processorId.value)
                st.setString(2, eventId)
                st.executeQuery().use { it.next() }
            }
        }

    override fun markProcessed(processorId: ProcessorId, eventId: String, at: Instant) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(INSERT_SQL).use { st ->
                listOf(processorId.value, eventId, at.atUtc())
                    .forEachIndexed { index, value -> st.setObject(index + 1, value) }
                st.executeUpdate()
            }
        }
    }

    override fun purgeProcessedBefore(cutoff: Instant): Int = dataSource.connection.use { connection ->
        connection.prepareStatement(PURGE_SQL).use { st ->
            st.setObject(1, cutoff.atUtc())
            st.executeUpdate()
        }
    }

    private fun Instant.atUtc(): OffsetDateTime = OffsetDateTime.ofInstant(this, ZoneOffset.UTC)

    private companion object {
        const val SELECT_SQL = "SELECT 1 FROM payment_webhook_events WHERE processor_id = ? AND event_id = ?"
        const val INSERT_SQL =
            "INSERT INTO payment_webhook_events (processor_id, event_id, processed_at) VALUES (?, ?, ?) " +
                "ON CONFLICT (processor_id, event_id) DO NOTHING"
        const val PURGE_SQL = "DELETE FROM payment_webhook_events WHERE processed_at < ?"
    }
}
