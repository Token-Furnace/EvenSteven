package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageTransport
import java.util.UUID

/**
 * Recognises a SIP MESSAGE that arrives again.
 *
 * RFC 3261 section 8.1.1.4: "In a new request created by a UAC outside of any
 * dialog, the Call-ID header field MUST be selected by the UAC as a globally
 * unique identifier over space and time". A MESSAGE is such a request
 * (RFC 3428), so the same id on the same account is the same text. Two accounts
 * on this phone can each get a copy of one request (forking), and both lines
 * must show it: the id counts per account.
 */
object SipMessageIntake {
    private const val INCOMING = "sip-in:"

    fun rowId(accountId: String, messageId: String): String = "$INCOMING$accountId:$messageId"

    /**
     * The row id for a new text, or null when this account already has it.
     * Earlier versions stored the bare [messageId]; such a row counts too.
     * Without an id nothing can be recognised as a repeat: every such text is new,
     * because showing one twice is better than losing one.
     */
    fun newRowId(accountId: String, messageId: String, stored: (String) -> VoipMessage?): String? {
        if (messageId.isBlank()) return rowId(accountId, UUID.randomUUID().toString())
        val id = rowId(accountId, messageId)
        if (stored(id) != null) return null
        val earlier = stored(messageId)?.takeIf {
            it.accountId == accountId &&
                it.direction == VoipMessageDirection.INCOMING &&
                it.transport == VoipMessageTransport.SIP_SIMPLE
        }
        return if (earlier == null) id else null
    }
}
