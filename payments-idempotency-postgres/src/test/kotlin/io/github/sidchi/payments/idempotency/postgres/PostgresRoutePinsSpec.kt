package io.github.sidchi.payments.idempotency.postgres

import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.github.sidchi.payments.routing.testing.routePinsContract
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.postgresql.ds.PGSimpleDataSource
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import javax.sql.DataSource

@EnabledIf(PostgresConfigured::class)
class PostgresRoutePinsSpec : FunSpec({
    /** Every call is a separate data source: a separate "instance" of the service with its own connections. */
    fun newDataSource(): DataSource = PGSimpleDataSource().apply { setURL(PostgresConfigured.url()) }

    val dataSource = newDataSource()
    PostgresRoutingSchema.create(dataSource)
    PostgresRoutingSchema.create(dataSource) // the DDL is idempotent

    fun truncate() = dataSource.connection.use { c ->
        c.createStatement().use { it.execute("TRUNCATE payment_route_pins") }
    }

    val key = IdempotencyKey("sub_synthetic_1:renewal:2026-12")
    val meridian = ProcessorId("meridian")
    val tessera = ProcessorId("tessera")

    include(routePinsContract { truncate().let { PostgresRoutePins(dataSource) } })

    test("a pin written by one instance is read by another, and survives the writer") {
        truncate()
        PostgresRoutePins(newDataSource()).pin(key, meridian)

        val other = PostgresRoutePins(newDataSource())
        other.pinnedTo(key) shouldBe meridian
        other.unpin(key)
        PostgresRoutePins(newDataSource()).pinnedTo(key).shouldBeNull()
    }

    test("instances racing to pin one key agree on a single winner") {
        val instances = List(4) { PostgresRoutePins(newDataSource()) }
        val candidates = List(16) { ProcessorId("processor-$it") }
        val pool = Executors.newFixedThreadPool(candidates.size)
        try {
            repeat(25) { round ->
                truncate()
                val raceKey = IdempotencyKey("${key.value}:$round")
                val start = CountDownLatch(1)
                val futures = candidates.mapIndexed { n, candidate ->
                    pool.submit(
                        Callable {
                            start.await()
                            instances[n % instances.size].pin(raceKey, candidate)
                        },
                    )
                }
                start.countDown()
                futures.forEach { it.get() }

                val seen = instances.map { it.pinnedTo(raceKey) }.toSet()
                seen.size shouldBe 1
                candidates shouldContain seen.single()
            }
        } finally {
            pool.shutdownNow()
        }
    }

    test("purgePinnedBefore sweeps only stale pins") {
        truncate()
        val clock = MutableClock()
        val pins = PostgresRoutePins(dataSource, clock)
        pins.pin(IdempotencyKey("stale"), meridian)
        clock.advance(Duration.ofDays(2))
        pins.pin(IdempotencyKey("fresh"), tessera)

        pins.purgePinnedBefore(clock.instant().minus(Duration.ofDays(1))) shouldBe 1

        pins.pinnedTo(IdempotencyKey("stale")).shouldBeNull()
        pins.pinnedTo(IdempotencyKey("fresh")) shouldBe tessera
    }
})
