package io.github.sidchi.payments.compliance

import io.github.sidchi.payments.domain.DeclineReason
import io.github.sidchi.payments.idempotency.ChargeResultCodec

/**
 * Stable storage names for [DeclineReason.Hard], for ledgers that persist a credential lock. The names are the same
 * ones [ChargeResultCodec] writes into stored charge results, so a database holds one vocabulary.
 */
public object HardDeclineCodes {
    private val all: List<DeclineReason.Hard> = listOf(
        DeclineReason.ExpiredCard, DeclineReason.InvalidCardNumber, DeclineReason.AccountClosed,
        DeclineReason.LostCard, DeclineReason.StolenCard, DeclineReason.PickUpCard, DeclineReason.SuspectedFraud,
        DeclineReason.TransactionNotPermitted, DeclineReason.RevokedAuthorization, DeclineReason.Unknown,
    )

    private val byCode: Map<String, DeclineReason.Hard> = all.associateBy(::encode)

    /** The storage name of [reason]. */
    public fun encode(reason: DeclineReason.Hard): String = ChargeResultCodec.reasonName(reason)

    /** The reason stored under [code]. A code this version does not know fails closed as [DeclineReason.Unknown]. */
    public fun decode(code: String): DeclineReason.Hard = byCode[code] ?: DeclineReason.Unknown
}
