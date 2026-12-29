package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessageStatus
import java.util.concurrent.ConcurrentHashMap

/**
 * Makes sure a provider send that breaks off never leaves its row SENDING.
 *
 * Broken off before the port was asked: nothing left the phone, so FAILED and
 * the user may retry. Broken off afterwards: the message may have been taken,
 * so UNKNOWN, which is shown but never offered for a resend. A row that
 * already has an outcome keeps it.
 */
class ProviderSendAttempts(
    private val status: (messageId: String) -> VoipMessageStatus?,
    private val setStatus: (messageId: String, status: VoipMessageStatus, errorDetail: String) -> Unit,
) {
    private val waiting: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The message is about to be stored as SENDING, but its own attempt has not begun. */
    fun queued(messageId: String) {
        waiting += messageId
    }

    /** The message could not be stored, so there is no attempt. */
    fun dropped(messageId: String) {
        waiting -= messageId
    }

    /** A sync pass must leave such a row to its own attempt, or it would go out twice. */
    fun isWaiting(messageId: String): Boolean = messageId in waiting

    /** Runs [send], which calls its argument right before the port is asked. The failure is returned for the log. */
    fun run(messageId: String, send: (handOver: () -> Unit) -> Unit): Result<Unit> {
        waiting -= messageId
        var mayHaveLeft = false
        return runCatching { send { mayHaveLeft = true } }
            .onFailure { breakOff(messageId, mayHaveLeft, SEND_ERROR) }
    }

    /** Ends a row that nobody will answer any more. True when it was still SENDING. */
    fun breakOff(messageId: String, mayHaveLeft: Boolean, errorDetail: String): Boolean = runCatching {
        val open = status(messageId) == VoipMessageStatus.SENDING
        if (open) setStatus(messageId, if (mayHaveLeft) VoipMessageStatus.UNKNOWN else VoipMessageStatus.FAILED, errorDetail)
        open
    }.getOrDefault(false) // storage itself is broken: the next sync pass finds the row again

    companion object {
        /** Fixed categories, never message content. */
        const val SEND_ERROR = "send_error"
        const val NO_SOURCE = "no_source"

        /** A queued picture still cannot be read: the text must not go alone (#13). */
        const val PICTURE_NOT_READY = "picture_not_ready"

        /** Send refused: the phone itself had no network at send time (#864 offline case). */
        const val OFFLINE = "offline"

        /** Offline send timeout retains the code for the existing localized 408 explanation. */
        const val OFFLINE_408 = "offline_408"

        /** The relay looked at the text and did not take it (or its config is unusable). */
        const val RELAY_REFUSED = "relay_refused"

        /** The relay refused before looking (bad/expired token, forbidden line). */
        const val RELAY_AUTH_REFUSED = "relay_auth_refused"
    }
}
