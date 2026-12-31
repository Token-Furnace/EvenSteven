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
 * A refusal is news whenever it arrives, also for a text sent before the app was restarted.
 * "Not confirmed" counts only for a text sent or retried since the app started, because the app
 * itself settles texts that way when it starts. What the start writes straight to the store
 * never comes here. SIM texts have their own notice.
 *
 * The repository calls [stored] and [changed] while it holds its lock. They only decide; [later]
 * runs the rest afterwards, on the thread that also opens and closes conversations. By then the
 * text may have another outcome, so each piece of waiting work runs only while the outcome it
 * was made for is still the newest one.
 */
class UnsentTextNotices(
    /** The conversation on screen; null also while the app is in the background or the phone is locked. */
    private val openThread: () -> String?,
    private val later: (() -> Unit) -> Unit,
    /** Posts the notice. Work that changes it afterwards goes through `ifCurrent`. */
    private val show: (message: VoipMessage, unconfirmed: Boolean, ifCurrent: (() -> Unit) -> Unit) -> Unit,
    private val clear: (message: VoipMessage) -> Unit,
) {
    private enum class Problem { NOT_SENT, UNCONFIRMED }

    /** One outcome that has a notice, or gets one soon. Compared by identity. */
    private class Notice(val message: VoipMessage, val problem: Problem)

    /** The newest notice of each text, until the person has seen it or it no longer holds. */
    private val current = HashMap<String, Notice>()

    /** Texts sent or retried by this run of the app that have no outcome yet: id to conversation. */
    private val underWay = HashMap<String, String>()

    /** Texts of this run with an outcome; a later report can still change it. The oldest go first. */
    private val finished = LinkedHashSet<String>()

    /** [message] was written to the store. */
    @Synchronized
    fun stored(message: VoipMessage) {
        if (message.isInternetSend() && message.status.isUnderWay()) begin(message)
    }

    /** The status of [before] was changed to [next]. */
    @Synchronized
    fun changed(before: VoipMessage, next: VoipMessageStatus) {
        if (!before.isInternetSend()) return
        // Retry sends the same row again.
        if (next.isUnderWay()) begin(before) else finish(before.id)
        val problem = next.problem()
        val earlier = before.status.problem()
        if (problem == earlier) return
        if (problem == null) {
            current.remove(before.id)
            later { if (!hasNotice(before.id)) clear(before) }
        } else if (problem == Problem.NOT_SENT || before.id in finished) {
            val notice = Notice(before, problem)
            current[before.id] = notice
            later { post(notice) }
        }
    }

    /** The conversation was opened: it shows its unsent texts itself. */
    fun seen(threadKey: String) = takeThread(threadKey).forEach { clear(it.message) }

    /** The text was deleted. */
    @Synchronized
    fun deleted(messageId: String) {
        underWay.remove(messageId)
        finished.remove(messageId)
        current.remove(messageId)?.let { later { clear(it.message) } }
    }

    /** The conversation was deleted. */
    @Synchronized
    fun threadDeleted(threadKey: String) {
        underWay.values.removeAll { it == threadKey }
        val gone = takeThread(threadKey)
        if (gone.isNotEmpty()) later { gone.forEach { clear(it.message) } }
    }

    /** Not synchronized as a whole: a slow notification service must not hold up a send. */
    private fun post(notice: Notice) {
        if (!isCurrent(notice)) return
        if (openThread() == notice.message.threadKey) {
            drop(notice)
        } else {
            show(notice.message, notice.problem == Problem.UNCONFIRMED) { change ->
                later { if (isCurrent(notice)) change() }
            }
        }
    }

    @Synchronized
    private fun isCurrent(notice: Notice) = current[notice.message.id] === notice

    @Synchronized
    private fun hasNotice(id: String) = id in current

    @Synchronized
    private fun drop(notice: Notice) {
        if (isCurrent(notice)) current.remove(notice.message.id)
    }

    @Synchronized
    private fun takeThread(threadKey: String): List<Notice> =
        current.values.filter { it.message.threadKey == threadKey }.onEach { current.remove(it.message.id) }

    private fun begin(message: VoipMessage) {
        finished.remove(message.id)
        underWay[message.id] = message.threadKey
    }

    /** A text that this run did not send stays unknown here. */
    private fun finish(id: String) {
        if (underWay.remove(id) == null) return
        finished += id
        if (finished.size > MAX_FINISHED) finished.remove(finished.first())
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
        const val MAX_FINISHED = 1_000
    }
}
