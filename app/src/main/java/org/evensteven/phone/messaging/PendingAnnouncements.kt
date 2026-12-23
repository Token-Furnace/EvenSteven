package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessageTransport

/**
 * #950: which stored incoming SIP texts still owe their notification.
 *
 * A SIP MESSAGE (RFC 3428 section 7) that was answered with 200 OK is not sent
 * again by its sender, and [SipMessageIntake] drops a repeat of a stored text.
 * So the row itself remembers that it is not announced yet, and the next
 * process start announces it.
 *
 * The mark is written with the row and cleared only after the notification was
 * posted. A process that stops between those two cannot tell whether the user
 * saw it, so we err on the side of announcing twice (the notification id is per
 * thread, so the second one replaces the first), never of losing it.
 *
 * The column defaults to 0: rows stored before this version are not announced.
 */
object PendingAnnouncements {
    const val COLUMN = "announce_pending"
    const val COLUMN_DEFINITION = "INTEGER NOT NULL DEFAULT 0"
    const val WHERE = "$COLUMN = 1 AND is_read = 0"

    fun isOwed(transport: VoipMessageTransport, isRead: Boolean): Boolean =
        transport == VoipMessageTransport.SIP_SIMPLE && !isRead
}
