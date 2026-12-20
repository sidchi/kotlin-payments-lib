package io.github.sidchi.payments.retry.scheduler

import io.github.sidchi.payments.domain.ChargeResult
import io.github.sidchi.payments.domain.FailureReason
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.github.sidchi.payments.retry.Attempt
import io.github.sidchi.payments.retry.RetryHistory
import io.github.sidchi.payments.retry.scheduler.testing.SampleRetryJobs
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.Duration

class RetryJobCodecSpec : FunSpec({
    val runAt = MutableClock.DEFAULT_START.plus(Duration.ofDays(3))

    test("a card request round-trips with description and metadata") {
        val request = SampleRetryJobs.request("sub_1:renewal")
        RetryJobCodec.decodeRequest(RetryJobCodec.encodeRequest(request)) shouldBe request
    }

    test("a wallet request round-trips with every optional field") {
        val request = SampleRetryJobs.walletRequest("sub_1:renewal")
        RetryJobCodec.decodeRequest(RetryJobCodec.encodeRequest(request)) shouldBe request
    }

    test("a parked and a finished history round-trip, FX conversion and unicode included") {
        val parked = SampleRetryJobs.parkedHistory("sub_1:renewal", runAt)
        val finished = SampleRetryJobs.approvedHistory("sub_1:renewal", runAt)
        RetryJobCodec.decodeHistory(RetryJobCodec.encodeHistory(parked)) shouldBe parked
        RetryJobCodec.decodeHistory(RetryJobCodec.encodeHistory(finished)) shouldBe finished
    }

    test("an empty history round-trips") {
        val empty = RetryHistory.start(IdempotencyKey("sub_1:renewal"))
        RetryJobCodec.decodeHistory(RetryJobCodec.encodeHistory(empty)) shouldBe empty
    }

    test("attempts 1 and 10 do not read each other's fields") {
        // Prefix matching must stop at the dot: "a1." must not match "a10.".
        val base = IdempotencyKey("sub_1:renewal")
        val attempts = (1..11).map { n ->
            Attempt(
                number = n,
                idempotencyKey = base,
                startedAt = MutableClock.DEFAULT_START.plusSeconds(n.toLong()),
                result = ChargeResult.Failed(
                    base,
                    FailureReason.PROCESSOR_UNAVAILABLE,
                    message = "attempt $n",
                ),
            )
        }
        val history = RetryHistory(base, attempts)
        RetryJobCodec.decodeHistory(RetryJobCodec.encodeHistory(history)) shouldBe history
    }

    test("an unknown version is refused rather than guessed at") {
        val request = RetryJobCodec.encodeRequest(SampleRetryJobs.request("k")) + ("v" to "99")
        val history = RetryJobCodec.encodeHistory(SampleRetryJobs.parkedHistory("k", runAt)) + ("v" to "99")
        shouldThrow<IllegalArgumentException> { RetryJobCodec.decodeRequest(request) }
        shouldThrow<IllegalArgumentException> { RetryJobCodec.decodeHistory(history) }
    }

    test("a missing field is named in the error") {
        val fields = RetryJobCodec.encodeRequest(SampleRetryJobs.request("k")) - "customerId"
        shouldThrow<IllegalArgumentException> { RetryJobCodec.decodeRequest(fields) }.message shouldBe
            "Missing field 'customerId'"
    }
})
