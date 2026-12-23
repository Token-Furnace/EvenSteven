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
 * - messages sort ascending by the provider's own monotonic insert key
 *   (Telephony.Sms._ID / MMS _id primary, SMS-before-MMS table-rank tie
 *   only when ids collide across tables) for thread display; the wall
 *   timestampMs stays display-only. Conversations expose last-message
 *   preview + unread count (inbox unread only) and sort newest first by
 *   each thread's latest-inserted monotonic key (wall lastTimestampMs
 *   display-only, clock-immune tie last);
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

    /** The people in one stored address; several = a group ("a;b"). */
    fun addressesOf(address: String): List<String> =
        address.split(';', ',').map(String::trim).filter(String::isNotEmpty)

    /** Most people one group picture message (MMS) may carry (#1106). */
    const val MAX_GROUP_MMS_RECIPIENTS = 10

    /** The people one typed or stored address names, each once (canonical identity). */
    fun distinctRecipients(address: String): List<String> =
        addressesOf(address).distinctBy(::canonicalAddress)

    /** Identity of one person: digits, or the text itself for e-mail and name senders. */
    fun canonicalAddress(address: String): String =
        if ('@' in address) address.trim().lowercase() else canonicalAddressDigits(address).ifEmpty { address.trim().lowercase() }

    /** A group has one key whatever the order of its members (#42); each name or e-mail sender has its own. */
    fun carrierThreadKey(subscriptionId: Int, address: String): String {
        val people = addressesOf(address)
        val who = if (people.size > 1) {
            people.map(::canonicalAddress).distinct().sorted().joinToString(";")
        } else {
            canonicalAddress(people.firstOrNull().orEmpty())
        }
        return "${carrierAccountId(subscriptionId)}|$who"
    }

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
     * Conversations sort newest-first by each thread's latest-inserted
     * monotonic key (matching the SIP repository's DESC insertion order);
     * each thread's messages sort ascending by insert key, so the last row
     * is the latest-inserted one (wall timestamps display-only).
     */
    fun mapHistory(
        rows: List<CarrierSmsRow>,
    ): Pair<List<VoipConversation>, Map<String, List<VoipMessage>>> {
        val rowsByThread = rows
            .groupBy { carrierThreadKey(it.subscriptionId, it.address) }
            .mapValues { (_, threadRows) ->
                // #609 follow-up: providerId is the provider's insert order
                // (Telephony.Sms._ID / MMS _id); ascending keeps oldest
                // inserted first under clock jumps. SMS rows (externalId==null)
                // rank 0 before MMS rows rank 1 only when ids collide across
                // tables; wall dateMs stays display-only.
                threadRows.sortedWith(compareBy({ it.providerId }, { tableRank(it) }))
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
                // #609 merged identity: the latest-inserted row's own id
                // (carrier:<providerId> or MMS external id), so the merged
                // conversations sort can key its unified sequence on it.
                lastMessageId = last.id,
            )
        }
        // #609 follow-up: newest-first by each thread's latest-inserted
        // monotonic key (max providerId per thread, same insert order as the
        // thread sort, SMS-before-MMS table-rank tie only when max ids collide
        // across tables); wall lastTimestampMs stays display-only. Ties that
        // survive (same max key) fall to threadKey ascending: deterministic and
        // clock-immune, never encounter order.
        val threadMaxKey = rowsByThread.mapValues { (_, threadRows) ->
            val lastRow = threadRows.last()
            lastRow.providerId to tableRank(lastRow)
        }
        val orderedConversations = conversations.sortedWith(
            compareByDescending<VoipConversation> { c -> threadMaxKey.getValue(c.threadKey).first }
                .thenByDescending<VoipConversation> { c -> threadMaxKey.getValue(c.threadKey).second }
                .thenBy<VoipConversation> { c -> c.threadKey }
        )
        return orderedConversations to byThread
    }

    /** SMS rows rank 0, picture-message (MMS) rows rank 1; ties ids across tables. */
    private fun tableRank(row: CarrierSmsRow): Int = if (row.externalId == null) 0 else 1

    private const val MAX_PREVIEW_CHARS = 100
}
