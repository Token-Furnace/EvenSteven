package org.evensteven.phone.service

import org.evensteven.counterjoin.JoinItem
import org.evensteven.counterjoin.JoinRow
import org.evensteven.counterjoin.joinPresentation
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageTransport

/**
 * Counter-join receive notification policy (#747), pure over stored rows.
 *
 * The incoming-message notification shows the joined text only once a set
 * has completed (joinPresentation yields a [JoinItem.Joined] whose piece rows
 * are all present and include the arriving row); until then it shows the
 * piece body with its counter, the normal incoming notification. Pieces are
 * never collapsed into a notification before completion, and a completed set
 * is shown once.
 */
object JoinNotificationPolicy {

    fun notificationBody(saved: VoipMessage, threadRows: List<VoipMessage>): String {
        if (saved.transport != VoipMessageTransport.SIP_SIMPLE ||
            saved.direction != VoipMessageDirection.INCOMING
        ) {
            return saved.body
        }
        val rows = if (threadRows.any { it.id == saved.id }) threadRows else threadRows + saved
        val items = joinPresentation(rows.map { it.toJoinRow() })
        for (item in items) {
            if (item is JoinItem.Joined && item.set.pieceRowIds.contains(saved.id)) {
                return item.set.text
            }
        }
        return saved.body
    }

    private fun VoipMessage.toJoinRow(): JoinRow = JoinRow(
        id = id,
        sender = remoteAddress,
        line = accountId,
        body = body,
        timestampMs = timestampMs,
        incoming = direction == VoipMessageDirection.INCOMING &&
            transport == VoipMessageTransport.SIP_SIMPLE,
    )
}
