package io.github.sidchi.payments.retry.scheduler.testing

import io.github.sidchi.payments.domain.CardBrand
import io.github.sidchi.payments.domain.ChargeInitiator
import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.FailureReason
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.domain.Wallet
import io.github.sidchi.payments.domain.WalletProvider
import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.github.sidchi.payments.idempotency.testing.SampleCharges
import io.github.sidchi.payments.retry.Attempt
import io.github.sidchi.payments.retry.AttemptSource
import io.github.sidchi.payments.retry.RetryHistory
import io.github.sidchi.payments.retry.RetryKeys
import io.github.sidchi.payments.retry.StopReason
import java.time.Duration
import java.time.Instant

/** Synthetic retry runs for scheduler and store tests. Tokens and ids are fake. */
public object SampleRetryJobs {
    /** A card renewal with a description and metadata, so codecs exercise their optional fields. */
    public fun request(key: String): ChargeRequest = SampleCharges.request(key).copy(description = "Synthetic renewal")

    /** A wallet charge with every optional wallet field set, initiated by the customer. */
    public fun walletRequest(key: String): ChargeRequest = SampleCharges.request(key).copy(
        paymentMethod = Wallet(WalletProvider.APPLE_PAY, "tok_synthetic_wallet_1", CardBrand.MASTERCARD, "4444"),
        initiator = ChargeInitiator.CUSTOMER,
        metadata = emptyMap(),
    )

    /**
     * A run that timed out once and was then declined for insufficient funds, parked until [nextAttemptAt]. The
     * decline moved the run to the `:retry-1` key.
     */
    public fun parkedHistory(key: String, nextAttemptAt: Instant): RetryHistory {
        val base = IdempotencyKey(key)
        val start = MutableClock.DEFAULT_START
        return RetryHistory(
            baseKey = base,
            attempts = listOf(
                Attempt(1, base, start, SampleCharges.failed(base, FailureReason.TIMEOUT)),
                Attempt(
                    2,
                    base,
                    start.plusSeconds(1),
                    SampleCharges.declined(base),
                    AttemptSource.CHARGE,
                ),
            ),
            nextAttemptAt = nextAttemptAt,
        )
    }

    /** [parkedHistory] extended by an approval under the `:retry-1` key, so the run is over. */
    public fun approvedHistory(key: String, nextAttemptAt: Instant): RetryHistory {
        val parked = parkedHistory(key, nextAttemptAt)
        val retryKey = RetryKeys.forGeneration(parked.baseKey, parked.declines)
        val approval = Attempt(
            number = 3,
            idempotencyKey = retryKey,
            startedAt = nextAttemptAt.plus(Duration.ofSeconds(1)),
            result = SampleCharges.approved(retryKey),
        )
        return parked.copy(
            attempts = parked.attempts + approval,
            nextAttemptAt = null,
            stopReason = StopReason.APPROVED,
        )
    }
}
