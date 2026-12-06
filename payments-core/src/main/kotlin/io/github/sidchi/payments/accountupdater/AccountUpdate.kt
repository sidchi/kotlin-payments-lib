package io.github.sidchi.payments.accountupdater

import io.github.sidchi.payments.domain.CardExpiry
import io.github.sidchi.payments.domain.TokenizedCard

/**
 * What an Account Updater service reports for one stored card.
 *
 * Card networks run updater services (Visa Account Updater, Mastercard Automatic Billing Updater) so merchants with
 * cards on file learn about reissues, renewals and closures **before** the next renewal declines. The responses below
 * follow the categories those services publicly document, simplified; the one-letter [code]s are this library's own
 * wire format, not a network's.
 *
 * Updates are always relative to the card that was **inquired about**: [NewExpiry] means "the card you sent us now
 * expires on ...". [applyTo] turns an update into a decision about the card currently on file, which may have changed
 * since the inquiry.
 */
public sealed interface AccountUpdate {
    /** Response code used in Account Updater files. */
    public val code: Char

    /**
     * The account was reissued under a new card number (lost/stolen reissue, product change, portfolio conversion).
     * The vault has stored the new number and issued [replacement]'s token; the brand may differ from the old card's.
     */
    public data class NewAccount(
        /** The replacement card: new token, last four and expiry. */
        public val replacement: TokenizedCard,
    ) : AccountUpdate {
        override val code: Char get() = 'A'
    }

    /** Same card number, new expiry (a routine renewal). */
    public data class NewExpiry(
        /** The renewed expiry. */
        public val expiry: CardExpiry,
    ) : AccountUpdate {
        override val code: Char get() = 'E'
    }

    /** The account is closed and has no replacement. Stop charging it and ask the customer for a new method. */
    public data object AccountClosed : AccountUpdate {
        override val code: Char get() = 'C'
    }

    /**
     * The issuer won't share updates for this account (the cardholder opted out, or the issuer needs them to call).
     * Treat the stored card as unusable and ask the customer directly.
     */
    public data object ContactCardholder : AccountUpdate {
        override val code: Char get() = 'Q'
    }

    /** The issuer participates and has nothing new: the card on file is still valid. */
    public data object NoChange : AccountUpdate {
        override val code: Char get() = 'V'
    }

    /**
     * The service couldn't match the card (issuer or brand doesn't participate, unknown account). Says nothing about
     * whether the card still works.
     */
    public data object NoMatch : AccountUpdate {
        override val code: Char get() = 'N'
    }
}

/** What to do with a card on file after an [AccountUpdate]. */
public sealed interface CardOnFileDecision {
    /** Keep charging [card]; [changed] is true when it differs from the card on file and must be saved. */
    public data class KeepCharging(
        /** The card to charge from now on. */
        public val card: TokenizedCard,
        /** True when [card] replaces the stored card. */
        public val changed: Boolean,
    ) : CardOnFileDecision

    /** The stored card can't be charged any more; ask the customer for a new payment method. */
    public data class RequestNewPaymentMethod(
        /** Why the card is unusable: [AccountUpdate.AccountClosed] or [AccountUpdate.ContactCardholder]. */
        public val reason: AccountUpdate,
    ) : CardOnFileDecision
}

/**
 * Decides what [current], the card on file now, should become given this update to the card whose token was
 * [inquiredToken].
 *
 * Batch responses arrive days after the inquiry and can race real-time updates, so two guards keep a late update from
 * undoing a newer one:
 *
 * - **Superseded token.** If [current] no longer has [inquiredToken], the card was already replaced (e.g. by a
 *   real-time update) and this response describes a card the merchant no longer holds: keep [current] unchanged,
 *   even if the response says the old card is closed.
 * - **Expiries only move forward.** A [AccountUpdate.NewExpiry] that isn't later than [current]'s expiry is ignored.
 */
public fun AccountUpdate.applyTo(
    current: TokenizedCard,
    inquiredToken: String = current.token,
): CardOnFileDecision {
    if (current.token != inquiredToken) return CardOnFileDecision.KeepCharging(current, changed = false)
    return when (this) {
        is AccountUpdate.NewAccount -> CardOnFileDecision.KeepCharging(replacement, changed = replacement != current)
        is AccountUpdate.NewExpiry ->
            if (expiry.yearMonth.isAfter(current.expiry.yearMonth)) {
                CardOnFileDecision.KeepCharging(current.copy(expiry = expiry), changed = true)
            } else {
                CardOnFileDecision.KeepCharging(current, changed = false)
            }
        AccountUpdate.AccountClosed, AccountUpdate.ContactCardholder ->
            CardOnFileDecision.RequestNewPaymentMethod(this)
        AccountUpdate.NoChange, AccountUpdate.NoMatch -> CardOnFileDecision.KeepCharging(current, changed = false)
    }
}
