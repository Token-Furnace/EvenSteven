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
 * Main thread only.
 */
internal class NewMessageSends {
    private class Send(
        val payload: NewMessageSendPayload,
        var listener: ((NewMessageSendPayload, VoipMessageSendResult) -> Boolean)?,
        var outcome: VoipMessageSendResult? = null,
    )

    private val sends = HashMap<String, Send>()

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
     * A recreated dialog takes over; an outcome that came in between is
     * delivered at once. False when this process does not know the send.
     */
    fun attach(token: String, listener: (NewMessageSendPayload, VoipMessageSendResult) -> Boolean): Boolean {
        val send = sends[token] ?: return false
        val outcome = send.outcome
        if (outcome == null) {
            send.listener = listener
        } else {
            sends.remove(token)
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

    /** The outcome is known. False when no dialog shows it, so the caller must tell the user. */
    fun settle(token: String, result: VoipMessageSendResult): Boolean {
        val send = sends[token] ?: return false
        val listener = send.listener
        if (listener == null) {
            send.outcome = result
            return false
        }
        sends.remove(token)
        return listener(send.payload, result)
    }

    companion object {
        val shared = NewMessageSends()
    }
}
