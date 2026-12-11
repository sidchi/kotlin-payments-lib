package io.github.sidchi.payments.sample

import io.github.sidchi.payments.domain.IdempotencyKey
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.time.Clock

internal const val IDEMPOTENCY_KEY_HEADER = "Idempotency-Key"
internal const val REPLAYED_HEADER = "Idempotent-Replayed"

/**
 * `POST /v1/charges`, `GET /health` and `GET /metrics` (Prometheus, the format the sample Grafana dashboard reads).
 *
 * The charge path blocks, so it runs on [chargeDispatcher]; Netty's event loop stays free to accept requests and to
 * answer health checks while every charge thread is waiting on a processor.
 */
internal fun Application.chargeApi(
    service: ChargeService,
    metrics: PrometheusMeterRegistry,
    chargeDispatcher: CoroutineDispatcher,
    clock: Clock = Clock.systemUTC(),
) {
    install(ContentNegotiation) { json() }
    install(StatusPages) {
        exception<BadRequestException> { call, cause ->
            call.respond(HttpStatusCode.BadRequest, ErrorReply(cause.message ?: "Bad request"))
        }
    }
    routing {
        get("/health") { call.respondText("ok") }
        get("/metrics") { call.respondText(metrics.scrape()) }
        post("/v1/charges") {
            val key = call.idempotencyKey()
            val request = call.receive<ChargeBody>().toChargeRequest(key)
            val outcome = withContext(chargeDispatcher) { service.charge(request) }
            call.send(outcome.toHttpReply(clock.instant()))
        }
    }
}

private fun ApplicationCall.idempotencyKey(): IdempotencyKey {
    val header = request.headers[IDEMPOTENCY_KEY_HEADER]
        ?: throw BadRequestException("Missing $IDEMPOTENCY_KEY_HEADER header")
    return field("$IDEMPOTENCY_KEY_HEADER header") { IdempotencyKey(header) }
}

private suspend fun ApplicationCall.send(reply: HttpReply) {
    if (reply.replayed) response.header(REPLAYED_HEADER, "true")
    reply.retryAfterSeconds?.let { response.header(HttpHeaders.RetryAfter, it.toString()) }
    respond(reply.status, reply.body)
}
