package io.github.sidchi.payments.observability.logging

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.sidchi.payments.gateway.ProcessorId
import io.github.sidchi.payments.idempotency.testing.SampleCharges
import io.github.sidchi.payments.observability.GatewayOperation
import io.github.sidchi.payments.observability.PaymentEvent
import io.github.sidchi.payments.observability.Samples
import io.github.sidchi.payments.observability.ScriptGateway
import io.github.sidchi.payments.retry.RetryEngine
import io.github.sidchi.payments.routing.CircuitState
import io.github.sidchi.payments.routing.CircuitTransition
import io.github.sidchi.payments.time.Sleeper
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.maps.shouldContainAll
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.shouldBe
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

private val loggerCount = AtomicInteger()

/** An observer on a fresh logback logger at [level], and the appender capturing its output. */
private fun capture(level: Level = Level.DEBUG): Pair<LoggingPaymentObserver, ListAppender<ILoggingEvent>> {
    val logger = LoggerFactory.getLogger("test.payments.${loggerCount.incrementAndGet()}") as Logger
    logger.level = level
    logger.isAdditive = false
    val appender = ListAppender<ILoggingEvent>().apply { start() }
    logger.addAppender(appender)
    return LoggingPaymentObserver(logger) to appender
}

// Logback keeps SLF4J 2 fluent-API pairs on the event; every pair this observer adds has a non-null value.
private val ILoggingEvent.fields: Map<String, Any>
    get() = keyValuePairs.orEmpty().associate { pair -> pair.key to checkNotNull(pair.value) }

class LoggingPaymentObserverSpec : FunSpec({
    val request = SampleCharges.request()
    val key = request.idempotencyKey

    test("a failed processor call is a WARN with structured fields") {
        val (observer, appender) = capture()

        observer.onEvent(
            PaymentEvent.GatewayCall(
                Samples.meridian,
                GatewayOperation.CHARGE,
                key,
                Samples.timeout(key),
                Duration.ofSeconds(3),
            ),
        )

        val line = appender.list.single()
        line.level shouldBe Level.WARN
        line.formattedMessage shouldBe "charge meridian-us failed (timeout) in 3000 ms"
        line.fields shouldContainAll mapOf(
            "event" to "gateway_call",
            "processor" to "meridian-us",
            "operation" to "charge",
            "idempotency_key" to key.value,
            "outcome" to "failed",
            "reason" to "timeout",
            "latency_ms" to 3000L,
        )
        line.fields shouldNotContainKey "raw_code"
    }

    test("a decline is an INFO that carries the raw network code") {
        val (observer, appender) = capture()

        observer.onEvent(
            PaymentEvent.GatewayCall(
                Samples.tessera,
                GatewayOperation.CHARGE,
                key,
                Samples.insufficientFunds(key),
                Duration.ofMillis(95),
            ),
        )

        val line = appender.list.single()
        line.level shouldBe Level.INFO
        line.fields shouldContainAll mapOf("reason" to "insufficient_funds", "raw_code" to "51")
    }

    test("a retry run logs each attempt, then a WARN when it gives up") {
        val (observer, appender) = capture()
        val engine = RetryEngine(
            ScriptGateway(Samples.meridian, Samples.unavailable, Samples.expiredCard),
            Samples.fastFailures,
            sleeper = Sleeper.NONE,
            random = Random(1),
            observer = observer,
        )

        engine.execute(request)

        appender.list.map { it.level } shouldContainExactly listOf(Level.INFO, Level.DEBUG, Level.WARN)
        val (retry, stop, gaveUp) = appender.list
        retry.formattedMessage shouldBe
            "attempt 1 for $key failed (processor_unavailable); retrying in 100 ms"
        retry.fields shouldContainAll
            mapOf("decision" to "retry", "category" to "transient_failure", "delay_ms" to 100L)
        stop.fields shouldContainAll mapOf("decision" to "stop", "stop_reason" to "hard_decline", "attempt" to 2)
        gaveUp.formattedMessage shouldBe "retry run $key gave up (hard_decline) after 2 attempt(s)"
        gaveUp.fields shouldContainAll mapOf("event" to "retry_run", "result" to "gave_up", "attempts" to 2)
    }

    test("a circuit opening is a WARN; closing again is an INFO") {
        val (observer, appender) = capture()
        val at = Instant.parse("2026-12-08T12:00:00Z")
        val id = ProcessorId("meridian-us")

        observer.onEvent(
            PaymentEvent.CircuitTransitioned(CircuitTransition(id, CircuitState.CLOSED, CircuitState.OPEN, at)),
        )
        observer.onEvent(
            PaymentEvent.CircuitTransitioned(CircuitTransition(id, CircuitState.HALF_OPEN, CircuitState.CLOSED, at)),
        )

        appender.list.map { it.level to it.formattedMessage } shouldContainExactly listOf(
            Level.WARN to "circuit for meridian-us closed -> open",
            Level.INFO to "circuit for meridian-us half_open -> closed",
        )
    }

    test("nothing is built or logged below the logger's level") {
        val (observer, appender) = capture(Level.WARN)

        val approved = Samples.approve(key)
        val call = PaymentEvent.GatewayCall(Samples.meridian, GatewayOperation.CHARGE, key, approved, Duration.ZERO)

        observer.onEvent(call)

        appender.list.shouldBeEmpty()
    }
})
