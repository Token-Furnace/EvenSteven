package org.evensteven.phone.data

import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.evensteven.phone.screening.CountryPhoneReader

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
 * - messages sort ascending by a unified key built per table (#1104):
 *   SMS _id and MMS _id are independent counters and must never be
 *   compared across tables. Within each table, rows walk providerId
 *   (that table's insert order, #609) carrying a monotonicized date —
 *   the running maximum of dateMs — so a backward clock jump cannot
 *   reorder a table's own rows, while the unified key
 *   (monotonicized date, table rank, providerId) still interleaves
 *   SMS and MMS rows by when they happened. The raw wall timestampMs
 *   stays display-only. Conversations expose last-message preview +
 *   unread count (inbox unread only) and sort newest first by each
 *   thread's latest unified key;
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

    /** Canonical grouping digits: NANP 11-digit forms fold to 10 digits; country-aware via the shared reader when [regionIso] is known (#1458). */
    fun canonicalAddressDigits(address: String, regionIso: String? = null): String {
        if (regionIso != null) {
            val text = CountryPhoneReader.phoneText(address) ?: return ""
            if (text.length >= 7) return org.evensteven.phone.screening.ScreeningRules.canonicalNumber(text, regionIso)
        }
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
    fun canonicalAddress(address: String, regionIso: String? = null): String =
        if ('@' in address) address.trim().lowercase() else canonicalAddressDigits(address, regionIso).ifEmpty { address.trim().lowercase() }

    /** A group has one key whatever the order of its members (#42); each name or e-mail sender has its own. */
    fun carrierThreadKey(subscriptionId: Int, address: String, regionIso: String? = null): String {
        // A retired subscription still has name senders and private markers.
        // Keep them distinct from phone numbers without changing MMS recipients.
        val who = addressesOf(address).map { person ->
            if (CountryPhoneReader.phoneText(person) == null) person.lowercase()
            else canonicalAddress(person, regionIso)
        }.distinct().sorted().joinToString(";")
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

    fun toMessage(row: CarrierSmsRow, regionIso: String? = null): VoipMessage = VoipMessage(
        id = row.externalId ?: carrierMessageId(row.providerId),
        threadKey = carrierThreadKey(row.subscriptionId, row.address, regionIso),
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

    /** Unified cross-table ordering key for one row (see class doc). */
    private data class OrderKey(val effectiveDateMs: Long, val tableRank: Int, val providerId: Long) : Comparable<OrderKey> {
        override fun compareTo(other: OrderKey): Int =
            compareValuesBy(this, other, OrderKey::effectiveDateMs, OrderKey::tableRank, OrderKey::providerId)
    }

    /**
     * One row's unified key, by position in [rows]. Per table, walking
     * providerId ascending (that table's insert order), the effective
     * date is the running maximum of dateMs: a backward clock jump pins
     * later-inserted rows to the newest date seen so far in their table,
     * so #609's within-table order survives, while rows of the other
     * table interleave by effective date (#1104) instead of by comparing
     * two independent _id counters as one sequence.
     */
    private fun orderKeys(rows: List<CarrierSmsRow>): List<OrderKey> {
        val keys = MutableList(rows.size) { OrderKey(Long.MIN_VALUE, 0, 0) }
        rows.indices.groupBy { tableRank(rows[it]) }.values.forEach { indexes ->
            var runningMax = Long.MIN_VALUE
            indexes.sortedBy { rows[it].providerId }.forEach { i ->
                runningMax = maxOf(runningMax, rows[i].dateMs)
                keys[i] = OrderKey(runningMax, tableRank(rows[i]), rows[i].providerId)
            }
        }
        return keys
    }

    /**
     * Group [rows] into conversations + per-thread messages.
     * Conversations sort newest-first by each thread's latest unified
     * key; each thread's messages sort ascending by the same key, so
     * the last row is the newest one for preview purposes (raw wall
     * timestamps stay display-only).
     */
    fun mapHistory(
        rows: List<CarrierSmsRow>,
        regionIso: String? = null,
        regionForSubscription: (Int) -> String? = { regionIso },
    ): Pair<List<VoipConversation>, Map<String, List<VoipMessage>>> {
        val keys = orderKeys(rows)
        val regions = rows.map { it.subscriptionId }.distinct().associateWith(regionForSubscription)
        val rowsByIndexThread = rows.indices.groupBy { index ->
            val row = rows[index]
            carrierThreadKey(row.subscriptionId, row.address, regions[row.subscriptionId])
        }
        val rowsByThread = rowsByIndexThread.mapValues { (_, indexes) ->
            indexes.sortedBy { keys[it] }.map { rows[it] }
        }
        val lastKeyByThread = rowsByIndexThread.mapValues { (_, indexes) -> indexes.maxOf { keys[it] } }
        val byThread = rowsByThread.mapValues { (_, threadRows) ->
            threadRows.map { toMessage(it, regions[it.subscriptionId]) }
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
        // Newest-first by each thread's latest unified key (the same key
        // that picks the thread's last row, so preview and conversation
        // order agree, #1104); wall lastTimestampMs stays display-only.
        // Ties that survive (equal keys) fall to threadKey ascending:
        // deterministic, never encounter order.
        val orderedConversations = conversations.sortedWith(
            compareByDescending<VoipConversation> { c -> lastKeyByThread.getValue(c.threadKey) }
                .thenBy<VoipConversation> { c -> c.threadKey }
        )
        return orderedConversations to byThread
    }

    /** One light provider row (id, SIM, address) used to find each thread's latest row. */
    data class ThreadSkeletonRow(
        val providerId: Long,
        val subscriptionId: Int,
        val address: String,
    )

    /**
     * Latest provider id per thread from a light scan of every row
     * (#1110). The history readers load every row now, so no windowed
     * read needs this any more; the helper stays (pure, tested) for
     * id-only scans that must pick one row per thread.
     */
    fun latestProviderIdPerThread(skeleton: List<ThreadSkeletonRow>, regionIso: String? = null): Map<String, Long> =
        skeleton.groupBy { carrierThreadKey(it.subscriptionId, it.address, regionIso) }
            .mapValues { (_, threadRows) -> threadRows.maxOf { it.providerId } }

    /** Provider ids to backfill: each missing thread's latest row, oldest thread first by id. */
    fun missingLatestIds(latestPerThread: Map<String, Long>, presentThreadKeys: Set<String>): List<Long> =
        latestPerThread.filterKeys { it !in presentThreadKeys }.values.sorted()

    /** SMS rows rank 0, picture-message (MMS) rows rank 1; unified-key tiebreak only. */
    private fun tableRank(row: CarrierSmsRow): Int = if (row.externalId == null) 0 else 1

    private const val MAX_PREVIEW_CHARS = 100
}
