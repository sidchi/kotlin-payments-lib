package io.github.sidchi.payments.idempotency.postgres

import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.routing.RoutePins
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import javax.sql.DataSource

/**
 * [RoutePins] backed by the `payment_route_pins` table (see [PostgresRoutingSchema]).
 *
 * A pin has to be visible to *every* instance that might retry the key: a charge that timed out on one pod is resumed
 * by a worker on another, and that worker must send it back to the processor that may hold it. Each operation is one
 * auto-committed statement, so a pin is durable the moment [pin] returns and there is no window in which another
 * instance can route the key elsewhere. Pinning twice is last-writer-wins on the one row.
 *
 * A database error propagates to the caller rather than being swallowed: a router that cannot record a pin must not go
 * on to treat the key as freely routable.
 *
 * Pins are removed by [unpin] when a processor decides the key. [purgePinnedBefore] sweeps pins nobody resolved.
 */
public class PostgresRoutePins(
    private val dataSource: DataSource,
    private val clock: Clock = Clock.systemUTC(),
) : RoutePins {
    override fun pinnedTo(key: IdempotencyKey): ProcessorId? = dataSource.connection.use { it.select(key) }

    override fun pin(key: IdempotencyKey, processorId: ProcessorId) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(UPSERT_SQL).use { st ->
                st.bind(key.value, processorId.value, clock.instant().truncatedTo(ChronoUnit.MICROS).toTimestamptz())
                st.executeUpdate()
            }
        }
    }

    override fun unpin(key: IdempotencyKey) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(DELETE_SQL).use { st ->
                st.bind(key.value)
                st.executeUpdate()
            }
        }
    }

    /** Deletes pins written before [cutoff] and returns how many there were. */
    public fun purgePinnedBefore(cutoff: Instant): Int = dataSource.connection.use { connection ->
        connection.prepareStatement(PURGE_SQL).use { st ->
            st.bind(cutoff.toTimestamptz())
            st.executeUpdate()
        }
    }

    private fun Connection.select(key: IdempotencyKey): ProcessorId? = prepareStatement(SELECT_SQL).use { st ->
        st.bind(key.value)
        st.executeQuery().use { it.toProcessorId() }
    }

    private companion object {
        const val SELECT_SQL = "SELECT processor_id FROM payment_route_pins WHERE idempotency_key = ?"

        const val UPSERT_SQL = """
            INSERT INTO payment_route_pins (idempotency_key, processor_id, pinned_at)
            VALUES (?, ?, ?)
            ON CONFLICT (idempotency_key)
            DO UPDATE SET processor_id = EXCLUDED.processor_id, pinned_at = EXCLUDED.pinned_at
        """

        const val DELETE_SQL = "DELETE FROM payment_route_pins WHERE idempotency_key = ?"

        const val PURGE_SQL = "DELETE FROM payment_route_pins WHERE pinned_at < ?"
    }
}

private fun ResultSet.toProcessorId(): ProcessorId? = if (next()) ProcessorId(getString("processor_id")) else null

private fun PreparedStatement.bind(vararg params: Any?) {
    params.forEachIndexed { i, value -> setObject(i + 1, value) }
}

private fun Instant.toTimestamptz(): OffsetDateTime = OffsetDateTime.ofInstant(this, ZoneOffset.UTC)
