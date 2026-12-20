package org.evensteven.phone.data

import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport

/**
 * Pure mapping from system telephony-provider SMS rows to the unified
 * Messages model (issue #42 overnight §1-B: SIM texts visible in the
 * Messages screen with history).
 *
 * The Android query lives in the proof-flavor reader; this mapper is
 * Android-free so the grouping/status policy is unit-testable:
 * - threads group by (subscriptionId, canonical address digits), so
 *   the same correspondent on two SIMs stays two threads, and format
 *   variants (+1…, 1…, bare national) group together via the same
 *   NANP canonicalization call screening uses;
 * - inbox rows are RECEIVED, sent-folder rows SENT, outbox QUEUED,
 *   failed FAILED (provider type constants mirror
 *   `android.provider.Telephony.Sms.MESSAGE_TYPE_*`);
 * - messages sort ascending by (timestamp, provider id) for thread
 *   display; conversations expose last-message preview + unread
 *   count (inbox unread only) and sort newest first;
 * - accountId is `carrier:<subscriptionId>` (never a SIP account id,
 *   so carrier threads can never collide with SIP threads), thread
 *   keys are `carrier:<subscriptionId>|<canonical digits>`, and
 *   message ids are `carrier:<providerId>`.
 */
object CarrierSmsHistoryMapper {

    const val MESSAGE_TYPE_INBOX = 1
    const val MESSAGE_TYPE_SENT = 2
    const val MESSAGE_TYPE_DRAFT = 3
    const val MESSAGE_TYPE_OUTBOX = 4
    const val MESSAGE_TYPE_FAILED = 5
    const val MESSAGE_TYPE_QUEUED = 6

    /** One provider row, as queried by the platform reader. */
    data class CarrierSmsRow(
        val providerId: Long,
        val subscriptionId: Int,
        val address: String,
        val body: String,
        val dateMs: Long,
        val type: Int,
        val read: Boolean,
        /** The carrier confirmed delivery of every part. */
        val delivered: Boolean = false,
        /** The radio never answered: sent or not is unknown. */
        val unconfirmed: Boolean = false,
        /** Set for rows that are not from the SMS table (picture messages). */
        val externalId: String? = null,
    )

    fun carrierAccountId(subscriptionId: Int): String = "carrier:$subscriptionId"

    /** Thread key of the pseudo-thread presenting the blocked folder (#448). */
    const val BLOCKED_THREAD_KEY = "carrier:blocked"

    /** Canonical grouping digits: NANP 11-digit forms fold to 10 digits. */
    fun canonicalAddressDigits(address: String): String {
        val digits = address.filter { it in '0'..'9' }
        return if (digits.length == 11 && digits.startsWith("1")) {
            digits.substring(1)
        } else {
            digits
        }
    }

    fun carrierThreadKey(subscriptionId: Int, address: String): String =
        "${carrierAccountId(subscriptionId)}|${canonicalAddressDigits(address)}"

    fun carrierMessageId(providerId: Long): String = "carrier:$providerId"

    private fun statusFor(type: Int): VoipMessageStatus = when (type) {
        MESSAGE_TYPE_INBOX -> VoipMessageStatus.RECEIVED
        MESSAGE_TYPE_SENT -> VoipMessageStatus.SENT
        MESSAGE_TYPE_FAILED -> VoipMessageStatus.FAILED
        MESSAGE_TYPE_OUTBOX, MESSAGE_TYPE_QUEUED, MESSAGE_TYPE_DRAFT ->
            VoipMessageStatus.QUEUED
        else -> VoipMessageStatus.UNKNOWN
    }

    private fun directionFor(type: Int): VoipMessageDirection =
        if (type == MESSAGE_TYPE_INBOX) {
            VoipMessageDirection.INCOMING
        } else {
            VoipMessageDirection.OUTGOING
        }

    fun toMessage(row: CarrierSmsRow): VoipMessage = VoipMessage(
        id = row.externalId ?: carrierMessageId(row.providerId),
        threadKey = carrierThreadKey(row.subscriptionId, row.address),
        accountId = carrierAccountId(row.subscriptionId),
        remoteAddress = row.address,
        remoteDisplayName = row.address,
        body = row.body,
        direction = directionFor(row.type),
        status = if (row.type == MESSAGE_TYPE_FAILED && row.unconfirmed) {
            VoipMessageStatus.UNKNOWN
        } else if (row.type == MESSAGE_TYPE_SENT && row.delivered) {
            VoipMessageStatus.DELIVERED
        } else {
            statusFor(row.type)
        },
        transport = VoipMessageTransport.CARRIER_SMS,
        timestampMs = row.dateMs,
        isRead = row.type != MESSAGE_TYPE_INBOX || row.read,
    )

    /**
     * Group [rows] into conversations + per-thread messages.
     * Conversations sort newest-first (matching the SIP repository's
     * DESC ordering); each thread's messages sort ascending.
     */
    fun mapHistory(
        rows: List<CarrierSmsRow>,
    ): Pair<List<VoipConversation>, Map<String, List<VoipMessage>>> {
        val rowsByThread = rows
            .groupBy { carrierThreadKey(it.subscriptionId, it.address) }
            .mapValues { (_, threadRows) ->
                threadRows.sortedWith(compareBy({ it.dateMs }, { it.providerId }))
            }
        val byThread = rowsByThread.mapValues { (_, threadRows) ->
            threadRows.map(::toMessage)
        }
        val conversations = byThread.map { (threadKey, messages) ->
            val last = messages.last()
            val lastRow = rowsByThread.getValue(threadKey).last()
            VoipConversation(
                threadKey = threadKey,
                accountId = carrierAccountId(lastRow.subscriptionId),
                remoteAddress = last.remoteAddress,
                remoteDisplayName = last.remoteDisplayName,
                lastMessagePreview = last.body.take(MAX_PREVIEW_CHARS),
                lastTimestampMs = last.timestampMs,
                unreadCount = messages.count {
                    it.direction == VoipMessageDirection.INCOMING && !it.isRead
                },
                transport = VoipMessageTransport.CARRIER_SMS,
            )
        }
        // #609: newest-first by wall timestampMs; equal timestamps fall back to
        // the provider's insert order (providerId), newest inserted first, so a
        // clock jump cannot reorder tied threads by encounter order.
        val lastProviderIds = rowsByThread.mapValues { (_, threadRows) -> threadRows.last().providerId }
        val orderedConversations = conversations.sortedWith(
            compareByDescending(VoipConversation::lastTimestampMs)
                .thenByDescending { lastProviderIds.getValue(it.threadKey) }
        )
        return orderedConversations to byThread
    }

    private const val MAX_PREVIEW_CHARS = 100
}
