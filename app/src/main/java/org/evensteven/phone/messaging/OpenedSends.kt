package org.evensteven.phone.messaging

import android.content.SharedPreferences
import org.evensteven.phone.eventlog.messages.ConversationProjection
import org.evensteven.phone.eventlog.messages.UnresolvedSendRow
import org.evensteven.phone.model.SendOutcomeRecord
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport

/**
 * Separate from the list's seen-preview IDs and from message read flags.
 * Only the ID and raw outcome are needed. A changed result needs a fresh visit.
 */
internal class OpenedSends(private val prefs: SharedPreferences) {
    private fun key(id: String) = "opened-send:$id"

    private fun opened(id: String, status: String) = prefs.getString(key(id), null) == status

    /** A visit covers every problem present then, even if only one fit on the list row. */
    fun recordVisit(outcomes: List<UnresolvedSendRow>): Boolean {
        val unseen = outcomes.filterNot { opened(it.id, it.status) }
        if (unseen.isEmpty()) return false
        val edit = prefs.edit()
        for (send in unseen) edit.putString(key(send.id), send.status)
        edit.apply()
        return true
    }

    fun forget(id: String) {
        if (prefs.contains(key(id))) prefs.edit().remove(key(id)).apply()
    }

    /** The DAO supplies an earlier ID only when a newer preview exists. */
    fun earlierProblem(
        row: ConversationProjection,
        unresolved: () -> List<UnresolvedSendRow>,
    ): SendOutcomeRecord? {
        val id = row.earlierId ?: return null
        val status = row.earlierStatus ?: return null
        val transport = row.earlierTransport ?: return null
        if (!opened(id, status)) return outcome(id, status, transport)
        if (row.sendCount < 2) return null
        // A late failure of an older send must not be hidden behind a seen one.
        val other = unresolved().firstOrNull { !opened(it.id, it.status) } ?: return null
        return outcome(other.id, other.status, other.transport)
    }

    private fun outcome(id: String, status: String, transport: String) = SendOutcomeRecord(
        id = id,
        status = VoipMessageStatus.valueOf(status),
        transport = runCatching { VoipMessageTransport.valueOf(transport) }
            .getOrDefault(VoipMessageTransport.SIP_SIMPLE),
    )
}
