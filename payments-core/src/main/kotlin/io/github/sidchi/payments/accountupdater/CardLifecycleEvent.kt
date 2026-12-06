package io.github.sidchi.payments.accountupdater

import io.github.sidchi.payments.domain.CardExpiry
import io.github.sidchi.payments.domain.TokenizedCard
import java.time.LocalDate

/**
 * Something an issuer reported about a card, as the simulated network sees it.
 *
 * Events are the simulator's input (tests and demos register them on a [SimulatedCardNetwork]) and the payload of
 * real-time notifications ([AccountUpdateListener]). Each event knows the [update] a merchant holding [token] should
 * receive.
 */
public sealed interface CardLifecycleEvent {
    /** Token of the card the event is about. */
    public val token: String

    /** First day the change is visible to inquiries. */
    public val effectiveOn: LocalDate

    /** The update a merchant holding [token] receives for this event alone. */
    public val update: AccountUpdate

    /** The account moved to a new card number; [replacement] is the new card as the vault tokenized it. */
    public data class Reissued(
        override val token: String,
        /** The new card. Its token must be new to the network. */
        public val replacement: TokenizedCard,
        override val effectiveOn: LocalDate,
    ) : CardLifecycleEvent {
        init {
            require(replacement.token != token) { "A reissued card needs a new token" }
        }

        override val update: AccountUpdate get() = AccountUpdate.NewAccount(replacement)
    }

    /** Same card number, new expiry. */
    public data class Renewed(
        override val token: String,
        /** The new expiry. */
        public val expiry: CardExpiry,
        override val effectiveOn: LocalDate,
    ) : CardLifecycleEvent {
        override val update: AccountUpdate get() = AccountUpdate.NewExpiry(expiry)
    }

    /** The account was closed without a replacement. */
    public data class Closed(
        override val token: String,
        override val effectiveOn: LocalDate,
    ) : CardLifecycleEvent {
        override val update: AccountUpdate get() = AccountUpdate.AccountClosed
    }

    /** The cardholder opted out of updates, or the issuer wants the merchant to contact them. */
    public data class CardholderOptedOut(
        override val token: String,
        override val effectiveOn: LocalDate,
    ) : CardLifecycleEvent {
        override val update: AccountUpdate get() = AccountUpdate.ContactCardholder
    }
}

/**
 * Receives Account Updater results pushed in real time, the way network-token lifecycle notifications and processor
 * webhooks deliver them, instead of waiting for the next batch.
 *
 * Apply the event with [AccountUpdate.applyTo], passing [CardLifecycleEvent.token] as the inquired token, so a push
 * that arrives after a newer change is ignored.
 */
public fun interface AccountUpdateListener {
    /** Called once per event, after the network has recorded it. */
    public fun onUpdate(event: CardLifecycleEvent)
}

/**
 * Asks for the current state of one card on demand: the real-time counterpart of a batch inquiry, used right before a
 * charge or right after an expired-card decline.
 */
public fun interface RealTimeAccountUpdater {
    /** The update for [card] as of now. */
    public fun inquire(card: TokenizedCard): AccountUpdate
}
