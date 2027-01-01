package io.github.sidchi.payments.idempotency.postgres

import io.github.sidchi.payments.domain.Currency
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.domain.Money
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.refund.ClaimResult
import io.github.sidchi.payments.refund.OriginalCharge
import io.github.sidchi.payments.refund.ReversalRequest
import io.github.sidchi.payments.refund.SettlementStatus
import io.github.sidchi.payments.refund.testing.refundLedgerContract
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.postgresql.ds.PGSimpleDataSource
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import javax.sql.DataSource

@EnabledIf(PostgresConfigured::class)
class PostgresRefundLedgerSpec : FunSpec({
    /** Every call is a separate data source: a separate "instance" of the service with its own connections. */
    fun newDataSource(): DataSource = PGSimpleDataSource().apply { setURL(PostgresConfigured.url()) }

    val dataSource = newDataSource()
    PostgresRefundSchema.create(dataSource)
    PostgresRefundSchema.create(dataSource) // the DDL is idempotent

    fun truncate() = dataSource.connection.use { c ->
        c.createStatement().use { it.execute("TRUNCATE payment_reversals, payment_refund_charges") }
    }

    include(
        refundLedgerContract(propertyIterations = 10) { clock ->
            truncate()
            PostgresRefundLedger(dataSource, clock)
        },
    )

    test("instances refunding one charge at once never overdraw it") {
        truncate()
        val charge = OriginalCharge(ProcessorId("meridian"), "mer_ch_synthetic_race", Money(1_000, Currency.USD))
        val instances = List(4) { PostgresRefundLedger(newDataSource()) }
        val pool = Executors.newFixedThreadPool(16)
        try {
            val start = CountDownLatch(1)
            val futures = List(16) { n ->
                pool.submit(
                    Callable {
                        start.await()
                        val request = ReversalRequest(IdempotencyKey("race-$n"), charge, Money(300, Currency.USD))
                        instances[n % instances.size].claim(request, SettlementStatus.SETTLED, Duration.ofMinutes(1))
                    },
                )
            }
            start.countDown()

            futures.map { it.get() }.filterIsInstance<ClaimResult.Claimed>() shouldHaveSize 3
            instances[0].balance(charge).available shouldBe Money(100, Currency.USD)
        } finally {
            pool.shutdownNow()
        }
    }
})
