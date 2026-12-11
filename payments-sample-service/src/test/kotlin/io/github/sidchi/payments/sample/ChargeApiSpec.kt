package io.github.sidchi.payments.sample

import io.github.sidchi.payments.gateway.mock.MockProcessor
import io.github.sidchi.payments.gateway.mock.MockProcessorConfig
import io.github.sidchi.payments.gateway.mock.MockProcessors
import io.github.sidchi.payments.gateway.mock.MockTokens
import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.github.sidchi.payments.time.Sleeper
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.testApplication
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.coroutines.Dispatchers
import java.time.Duration

private class Api(
    val client: HttpClient,
    val meridian: MockProcessor,
    val tessera: MockProcessor,
    val clock: MutableClock,
) {
    suspend fun charge(
        key: String?,
        token: String = MockTokens.APPROVE,
        amountMinor: Long = 1999,
        currency: String = "USD",
    ): HttpResponse = client.post("/v1/charges") {
        key?.let { header(IDEMPOTENCY_KEY_HEADER, it) }
        contentType(ContentType.Application.Json)
        setBody(ChargeBody(amountMinor, currency, "cus_synthetic", CardBody(token, "visa", "4242", "12/29")))
    }
}

/** Runs [block] against the real routes, with instant processors and a clock the test moves. */
private fun withApi(block: suspend Api.() -> Unit) = testApplication {
    val clock = MutableClock()
    val meridian = MockProcessors.meridian(sleeper = Sleeper.NONE)
    val tessera = MockProcessors.tessera(
        config = MockProcessorConfig(capabilities = MockProcessors.TESSERA_CAPABILITIES),
        sleeper = Sleeper.NONE,
    )
    val metrics = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
    val service = chargeService(listOf(meridian, tessera), metrics, clock)
    application { chargeApi(service, metrics, Dispatchers.IO, clock) }
    val client = createClient { install(ContentNegotiation) { json() } }
    Api(client, meridian, tessera, clock).block()
}

class ChargeApiSpec : FunSpec({
    test("approves, then replays the same answer without calling the processor again") {
        withApi {
            val first = charge("sub_1:2026-12")
            val second = charge("sub_1:2026-12")

            first.status shouldBe HttpStatusCode.OK
            first.headers[REPLAYED_HEADER] shouldBe null
            second.headers[REPLAYED_HEADER] shouldBe "true"
            second.body<ChargeReply>() shouldBe first.body<ChargeReply>()
            meridian.calls shouldBe 1L
        }
    }

    test("a decline is a 200 that carries the normalized reason") {
        withApi {
            val response = charge("sub_2", token = MockTokens.decline("51"))

            response.status shouldBe HttpStatusCode.OK
            val reply = response.body<ChargeReply>()
            reply.status shouldBe "declined"
            reply.declineReason shouldBe "InsufficientFunds"
        }
    }

    test("a key reused for a different amount is refused") {
        withApi {
            charge("sub_3", amountMinor = 1999)

            val response = charge("sub_3", amountMinor = 2999)

            response.status shouldBe HttpStatusCode.UnprocessableEntity
            response.body<ChargeReply>().status shouldBe "key_reused"
            meridian.calls shouldBe 1L
        }
    }

    test("after a lost response the key waits out its lease, then finds the charge instead of sending it again") {
        withApi {
            val lost = charge("sub_4", token = MockTokens.TIMEOUT_AFTER_PROCESSING)
            val tooSoon = charge("sub_4", token = MockTokens.TIMEOUT_AFTER_PROCESSING)
            clock.advance(Duration.ofSeconds(61))
            val recovered = charge("sub_4", token = MockTokens.TIMEOUT_AFTER_PROCESSING)

            lost.status shouldBe HttpStatusCode.Accepted
            tooSoon.status shouldBe HttpStatusCode.Conflict
            tooSoon.headers[HttpHeaders.RetryAfter] shouldBe "60"
            recovered.status shouldBe HttpStatusCode.OK
            recovered.body<ChargeReply>().status shouldBe "approved"
            meridian.calls shouldBe 1L
            tessera.calls shouldBe 0L
        }
    }

    test("when every processor is unavailable the client is told to retry") {
        withApi {
            val response = charge("sub_5", token = MockTokens.UNAVAILABLE)

            response.status shouldBe HttpStatusCode.ServiceUnavailable
            response.headers[HttpHeaders.RetryAfter] shouldBe "1"
            meridian.calls shouldBe 1L
            tessera.calls shouldBe 1L
        }
    }

    test("a missing idempotency key is a 400 and nothing is charged") {
        withApi {
            val response = charge(key = null)

            response.status shouldBe HttpStatusCode.BadRequest
            response.body<ErrorReply>().error shouldContain IDEMPOTENCY_KEY_HEADER
            meridian.calls shouldBe 0L
        }
    }

    test("an unknown currency is a 400 naming the field") {
        withApi {
            val response = charge("sub_6", currency = "XXQ")

            response.status shouldBe HttpStatusCode.BadRequest
            response.body<ErrorReply>() shouldBe ErrorReply("Invalid currency")
        }
    }

    test("a raw card number sent as a token is rejected without being echoed") {
        withApi {
            val testCardNumber = "4111111111111111"

            val response = charge("sub_7", token = testCardNumber)

            response.status shouldBe HttpStatusCode.BadRequest
            response.bodyAsText() shouldNotContain testCardNumber
            meridian.calls shouldBe 0L
        }
    }

    test("exposes health and the library's meters to Prometheus") {
        withApi {
            charge("sub_8")

            client.get("/health").bodyAsText() shouldBe "ok"
            val scrape = client.get("/metrics").bodyAsText()
            scrape shouldContain "payments_gateway_calls_seconds_count"
            scrape shouldContain "payments_router_routes_total"
        }
    }
})
