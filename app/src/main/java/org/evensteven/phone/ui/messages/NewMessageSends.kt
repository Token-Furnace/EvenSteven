package org.evensteven.phone.ui.messages

import org.evensteven.phone.messaging.VoipMessageSendResult
import java.util.UUID

/**
 * Texts sent from the new-message dialog whose outcome is not known yet. The
 * radio can take a minute, and the dialog may be recreated meanwhile (rotation,
 * dark mode). The new dialog finds its send here by token, so Send stays off
 * and the outcome reaches the screen the user sees; without it the same text
 * could go out twice.
 *
 * A reported outcome stays known for a while: when the app is in the
 * background, the system still holds the saved state from before the outcome
 * and may bring the dialog back from it.
 *
 * Main thread only.
 */
internal class NewMessageSends {
    private class Send(
        val payload: NewMessageSendPayload,
        var listener: ((NewMessageSendPayload, VoipMessageSendResult) -> Boolean)?,
        var outcome: VoipMessageSendResult? = null,
    )

    private val sends = LinkedHashMap<String, Send>()

    /** A send starts; the returned token survives in the dialog's saved state. */
    fun begin(
        payload: NewMessageSendPayload,
        listener: (NewMessageSendPayload, VoipMessageSendResult) -> Boolean,
    ): String {
        // Random, not a counter: a token saved before the app was stopped must stay unknown.
        val token = UUID.randomUUID().toString()
        sends[token] = Send(payload, listener)
        return token
    }

    /**
     * A recreated dialog takes over; an outcome that is already known is
     * delivered at once. False when this process does not know the send.
     */
    fun attach(token: String, listener: (NewMessageSendPayload, VoipMessageSendResult) -> Boolean): Boolean {
        val send = sends[token] ?: return false
        val outcome = send.outcome
        if (outcome == null) {
            send.listener = listener
        } else {
            listener(send.payload, outcome)
        }
        return true
    }

    /** The dialog left the screen; it may come back. */
    fun detach(token: String) {
        sends[token]?.listener = null
    }

    /** The user closed the dialog: nobody will ask for the outcome. */
    fun forget(token: String) {
        sends.remove(token)
    }

    /** True while this token's send is in flight: entry exists and outcome unset, detached counts. */
    fun isOutstanding(token: String): Boolean {
        val send = sends[token] ?: return false
        return send.outcome == null
    }

    /** True while any send is in flight (entry exists, outcome unset), detached counts. */
    fun hasOutstandingSend(): Boolean = sends.values.any { it.outcome == null }

    /** Register [hook] to fire exactly once when [token] settles — even if forgotten or detached first. */
    fun onTokenSettle(token: String, hook: () -> Unit) {
        settleHooks[token] = hook
    }

    private fun fireHook(token: String) {
        settleHooks.remove(token)?.invoke()
    }

    /** The outcome is known. False when no dialog shows it, so the caller must tell the user. */
    fun settle(token: String, result: VoipMessageSendResult): Boolean {
        // Round4: a forgotten/detached token still settles, so its per-token hook
        // fires exactly once even when the early returns below would skip it.
        val send = sends[token]
        if (send == null) {
            fireHook(token)
            return false
        }
        if (send.outcome != null) {
            fireHook(token)
            return false
        }
        send.outcome = result
        val listener = send.listener
        send.listener = null
        dropOldOutcomes()
        val showed = listener != null && listener(send.payload, result)
        fireHook(token)
        return showed
    }

    private val settleHooks = mutableMapOf<String, () -> Unit>()

    private fun dropOldOutcomes() {
        val settled = sends.filterValues { it.outcome != null }.keys
        settled.take(maxOf(0, settled.size - KEPT_OUTCOMES)).forEach(sends::remove)
    }

    companion object {
        val shared = NewMessageSends()
        const val KEPT_OUTCOMES = 8
    }
}
