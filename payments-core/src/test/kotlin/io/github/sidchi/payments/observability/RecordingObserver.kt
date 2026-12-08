package io.github.sidchi.payments.observability

import java.util.concurrent.CopyOnWriteArrayList

/** Keeps every event it receives, in order. */
internal class RecordingObserver : PaymentObserver {
    val events: MutableList<PaymentEvent> = CopyOnWriteArrayList()

    override fun onEvent(event: PaymentEvent) {
        events += event
    }

    inline fun <reified E : PaymentEvent> eventsOf(): List<E> = events.filterIsInstance<E>()
}
