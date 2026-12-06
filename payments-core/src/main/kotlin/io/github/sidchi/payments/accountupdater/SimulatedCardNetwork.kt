package io.github.sidchi.payments.accountupdater

import io.github.sidchi.payments.domain.CardBrand
import io.github.sidchi.payments.domain.CardExpiry
import io.github.sidchi.payments.domain.TokenizedCard
import java.time.Clock
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The issuer side of an Account Updater service, simulated: a registry of [CardLifecycleEvent]s that answers
 * inquiries (batch, via [AccountUpdaterSimulator], or real-time, via [inquire]) and pushes each event to subscribed
 * [AccountUpdateListener]s.
 *
 * An inquiry replays the card's events up to the inquiry date and **follows reissues**: if `tok_a` was reissued as
 * `tok_b` and `tok_b` was then renewed, an inquiry for `tok_a` returns `tok_b` with the renewed expiry. Events on a
 * token after it was reissued are ignored for that chain (the old number closing after its replacement is routine).
 * A closure or opt-out anywhere along the chain ends it.
 *
 * Cards whose brand isn't in [participatingBrands] get [AccountUpdate.NoMatch]; participating cards with no events
 * get [AccountUpdate.NoChange]. All cards and tokens are synthetic.
 *
 * Thread-safe. Listeners are called on the registering thread after the event is stored; a listener that throws
 * propagates to the caller of [record], with the event already recorded.
 */
public class SimulatedCardNetwork(
    /** Brands whose issuers take part in the service. */
    public val participatingBrands: Set<CardBrand> = DEFAULT_PARTICIPATING_BRANDS,
    private val clock: Clock = Clock.systemUTC(),
) : RealTimeAccountUpdater {
    private val lock = Any()
    private val eventsByToken = mutableMapOf<String, MutableList<CardLifecycleEvent>>()
    private val replacementTokens = mutableSetOf<String>()
    private val listeners = CopyOnWriteArrayList<AccountUpdateListener>()

    /** Number of events recorded. */
    public val size: Int get() = synchronized(lock) { eventsByToken.values.sumOf { it.size } }

    /**
     * Records [event] and notifies listeners.
     *
     * @throws IllegalArgumentException if a reissue's replacement token was already used by another reissue or
     *   already has events of its own (tokens identify exactly one card number).
     */
    public fun <E : CardLifecycleEvent> record(event: E): E {
        synchronized(lock) {
            if (event is CardLifecycleEvent.Reissued) {
                val newToken = event.replacement.token
                require(newToken !in replacementTokens && newToken !in eventsByToken) {
                    "Replacement token is already in use"
                }
                replacementTokens += newToken
            }
            eventsByToken.getOrPut(event.token) { mutableListOf() } += event
        }
        listeners.forEach { it.onUpdate(event) }
        return event
    }

    /** Records that [card] was reissued as [replacement] on [effectiveOn]. */
    public fun reissue(
        card: TokenizedCard,
        replacement: TokenizedCard,
        effectiveOn: LocalDate = today(),
    ): CardLifecycleEvent.Reissued = record(CardLifecycleEvent.Reissued(card.token, replacement, effectiveOn))

    /** Records that [card] was renewed with [newExpiry] on [effectiveOn]. */
    public fun renew(
        card: TokenizedCard,
        newExpiry: CardExpiry,
        effectiveOn: LocalDate = today(),
    ): CardLifecycleEvent.Renewed = record(CardLifecycleEvent.Renewed(card.token, newExpiry, effectiveOn))

    /** Records that [card]'s account was closed on [effectiveOn]. */
    public fun close(card: TokenizedCard, effectiveOn: LocalDate = today()): CardLifecycleEvent.Closed =
        record(CardLifecycleEvent.Closed(card.token, effectiveOn))

    /** Records that [card]'s holder opted out of updates on [effectiveOn]. */
    public fun optOut(card: TokenizedCard, effectiveOn: LocalDate = today()): CardLifecycleEvent.CardholderOptedOut =
        record(CardLifecycleEvent.CardholderOptedOut(card.token, effectiveOn))

    /** Subscribes [listener] to every event recorded from now on. Close the returned handle to unsubscribe. */
    public fun subscribe(listener: AccountUpdateListener): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }

    /** The update for [card] as of today (in the network clock's zone). */
    override fun inquire(card: TokenizedCard): AccountUpdate = inquire(card, today())

    /** The update for [card] considering only events effective on or before [asOf]. */
    public fun inquire(card: TokenizedCard, asOf: LocalDate): AccountUpdate {
        if (card.brand !in participatingBrands) return AccountUpdate.NoMatch
        val latest = synchronized(lock) { replay(card, asOf) }
        return when (latest) {
            is ChainEnd.Terminal -> latest.update
            is ChainEnd.Card -> when {
                latest.card.token != card.token -> AccountUpdate.NewAccount(latest.card)
                latest.card.expiry != card.expiry -> AccountUpdate.NewExpiry(latest.card.expiry)
                else -> AccountUpdate.NoChange
            }
        }
    }

    private sealed interface ChainEnd {
        data class Card(val card: TokenizedCard) : ChainEnd

        data class Terminal(val update: AccountUpdate) : ChainEnd
    }

    /** Replays [card]'s events up to [asOf], following reissues. Call with [lock] held. */
    private fun replay(card: TokenizedCard, asOf: LocalDate): ChainEnd {
        var current = card
        val events = eventsByToken[card.token].orEmpty()
            .filter { !it.effectiveOn.isAfter(asOf) }
            .sortedBy { it.effectiveOn } // stable: same-day events keep registration order
        for (event in events) {
            val end = when (event) {
                is CardLifecycleEvent.Renewed -> {
                    current = current.withLaterExpiry(event.expiry)
                    null
                }
                // Chains are acyclic because replacement tokens must be new (see record).
                is CardLifecycleEvent.Reissued -> replay(event.replacement, asOf)
                is CardLifecycleEvent.Closed, is CardLifecycleEvent.CardholderOptedOut ->
                    ChainEnd.Terminal(event.update)
            }
            if (end != null) return end
        }
        return ChainEnd.Card(current)
    }

    private fun TokenizedCard.withLaterExpiry(candidate: CardExpiry): TokenizedCard =
        if (candidate.yearMonth.isAfter(expiry.yearMonth)) copy(expiry = candidate) else this

    private fun today(): LocalDate = LocalDate.now(clock)

    /** Defaults. */
    public companion object {
        /** Brands that take part by default; [CardBrand.OTHER] does not. */
        public val DEFAULT_PARTICIPATING_BRANDS: Set<CardBrand> =
            setOf(CardBrand.VISA, CardBrand.MASTERCARD, CardBrand.AMEX, CardBrand.DISCOVER)
    }
}
