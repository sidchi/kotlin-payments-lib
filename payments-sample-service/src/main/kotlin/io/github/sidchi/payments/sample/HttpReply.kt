package io.github.sidchi.payments.sample

import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.FailureReason
import io.github.sidchi.payments.idempotency.IdempotentOutcome
import io.ktor.http.HttpStatusCode
import java.time.Duration
import java.time.Instant

private const val MILLIS_TO_ROUND_UP = 999L

/** An [IdempotentOutcome] expressed in HTTP. */
internal data class HttpReply(
    val status: HttpStatusCode,
    val body: ChargeReply,
    /** True when the processor was not called because the key already had a result. */
    val replayed: Boolean = false,
    val retryAfterSeconds: Long? = null,
)

/**
 * | Outcome | Status | The client should |
 * |---|---|---|
 * | approved, declined | 200 | act on it; a decline is a successful API call |
 * | unknown (timeout, dropped connection) | 202 | retry later with the **same** key |
 * | processor unavailable or rate limited | 503 + `Retry-After` | retry with the same key |
 * | processor rejected the request | 422 | fix the request |
 * | blocked by a reattempt rule | 422 | not retry now; ask for another payment method |
 * | same key in flight | 409 + `Retry-After` | wait, then retry |
 * | same key, different request | 422 | fix the bug that reused the key |
 */
internal fun IdempotentOutcome.toHttpReply(now: Instant): HttpReply = when (this) {
    is IdempotentOutcome.Executed -> result.toHttpReply()
    is IdempotentOutcome.Replayed -> result.toHttpReply().copy(replayed = true)
    is IdempotentOutcome.InProgress -> HttpReply(
        status = HttpStatusCode.Conflict,
        body = ChargeReply("in_progress"),
        retryAfterSeconds = wholeSecondsBetween(now, retryAfter),
    )
    is IdempotentOutcome.KeyReused -> HttpReply(HttpStatusCode.UnprocessableEntity, ChargeReply("key_reused"))
}

private fun ChargeResult.toHttpReply(): HttpReply = when (this) {
    is ChargeResult.Approved -> HttpReply(HttpStatusCode.OK, ChargeReply("approved", chargeId))
    is ChargeResult.Declined ->
        HttpReply(HttpStatusCode.OK, ChargeReply("declined", chargeId, decline.reason.toString()))
    is ChargeResult.Failed -> when {
        !reason.outcomeKnown -> HttpReply(HttpStatusCode.Accepted, ChargeReply("unknown"))
        reason == FailureReason.INVALID_REQUEST ->
            HttpReply(HttpStatusCode.UnprocessableEntity, ChargeReply("invalid"))
        reason == FailureReason.REATTEMPT_BLOCKED ->
            HttpReply(HttpStatusCode.UnprocessableEntity, ChargeReply("reattempt_blocked"))
        else -> HttpReply(HttpStatusCode.ServiceUnavailable, ChargeReply("unavailable"), retryAfterSeconds = 1)
    }
}

/** Rounded up, and at least 1, so a client that obeys it doesn't come back too early. */
private fun wholeSecondsBetween(from: Instant, to: Instant): Long =
    Duration.between(from, to).plusMillis(MILLIS_TO_ROUND_UP).seconds.coerceAtLeast(1)
