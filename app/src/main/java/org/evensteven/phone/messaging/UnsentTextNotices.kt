package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport

/**
 * Decides when an internet text (SIP or provider) that was not sent gets a notice (#1624):
 * it ended failed, rejected or not confirmed, and its conversation is not on screen.
 *
 * SENT means that the server took the text, so it never gives a notice, although the
 * conversation shows it as "Not confirmed" until a delivery report comes. Only the stored
 * UNKNOWN is a text without any answer.
 *
 * Only texts that were sent or retried since the app started count: a text that the last run
 * of the app left open is settled quietly. SIM texts have their own notice.
 *
 * The repository calls [stored] and [changed] while it holds its lock. They only decide;
 * [later] runs the rest afterwards, on the thread that also opens and closes conversations.
 */
class UnsentTextNotices(
    /** The conversation on screen; null also while the app is in the background or the phone is locked. */
    private val openThread: () -> String?,
    private val later: (() -> Unit) -> Unit,
    private val show: (message: VoipMessage, unconfirmed: Boolean) -> Unit,
    private val clear: (message: VoipMessage) -> Unit,
) {
    private enum class Problem { NOT_SENT, UNCONFIRMED }

    /** Ids of the texts sent or retried by this run of the app; the oldest go first. */
    private val sentNow = LinkedHashSet<String>()

    /** [message] was written to the store. */
    @Synchronized
    fun stored(message: VoipMessage) {
        if (message.isInternetSend() && message.status.isUnderWay()) remember(message.id)
    }

    /** The status of [before] was changed to [next]. */
    @Synchronized
    fun changed(before: VoipMessage, next: VoipMessageStatus) {
        if (!before.isInternetSend()) return
        // Retry sends the same row again.
        if (next.isUnderWay()) remember(before.id)
        val problem = next.problem()
        val earlier = before.status.problem()
        if (problem == earlier) return
        if (problem == null) {
            later { clear(before) }
        } else if (before.id in sentNow) {
            later { if (openThread() != before.threadKey) show(before, problem == Problem.UNCONFIRMED) }
        }
    }

    private fun remember(id: String) {
        sentNow += id
        if (sentNow.size > MAX_IDS) sentNow.remove(sentNow.first())
    }

    private fun VoipMessage.isInternetSend() =
        direction == VoipMessageDirection.OUTGOING && transport != VoipMessageTransport.CARRIER_SMS

    private fun VoipMessageStatus.isUnderWay() =
        this == VoipMessageStatus.QUEUED || this == VoipMessageStatus.SENDING

    private fun VoipMessageStatus.problem(): Problem? = when (this) {
        VoipMessageStatus.FAILED, VoipMessageStatus.REJECTED -> Problem.NOT_SENT
        VoipMessageStatus.UNKNOWN -> Problem.UNCONFIRMED
        else -> null
    }

    private companion object {
        const val MAX_IDS = 1_000
    }
}
