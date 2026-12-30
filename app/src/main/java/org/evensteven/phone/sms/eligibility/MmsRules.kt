package org.evensteven.phone.sms.eligibility

import org.evensteven.phone.data.CarrierSmsHistoryMapper

/** Pure decisions for live picture and group messages (#42, #450); no Android, no content in logs. */
internal object MmsRules {
    /**
     * Stored for a message without a readable From. OMA-TS-MMS_ENC section
     * 7.2 lets the originator be hidden, so this is not a broken message.
     * Same token as the AOSP Messaging app.
     */
    const val UNKNOWN_SENDER = "\u02BCUNKNOWN_SENDER!\u02BC"

    /** `ct_l` prefix of an announcement that could not be read: there is no address to download from. */
    const val UNREADABLE = "unparsed://"
    /** `ct_l` prefix of a received row whose parts are still being written. */
    const val INCOMPLETE = "incomplete:"

    /** A result older than this is not coming any more (the platform gives up after minutes). */
    const val RESULT_WINDOW_MS = 3_600_000L

    private fun same(address: String) = CarrierSmsHistoryMapper.canonicalAddress(address)

    /** The people a stored or typed address names, each once. */
    fun recipients(address: String): List<String> = CarrierSmsHistoryMapper.distinctRecipients(address)

    /** True when [people] is a group a picture message can carry: 1..10 people (#1106). */
    fun pictureRecipientsOk(people: List<String>): Boolean =
        people.size in 1..CarrierSmsHistoryMapper.MAX_GROUP_MMS_RECIPIENTS

    /** A hidden or name-only sender cannot be written to. */
    fun canReceive(address: String): Boolean = '@' in address || address.any { it in '0'..'9' }

    /** One stored message as far as people are concerned. */
    data class People(val from: String?, val to: List<String>, val cc: List<String>)

    /**
     * Our own number when the SIM does not tell it: a received message with
     * exactly one recipient was addressed to us. A wrong answer would drop a
     * real member from a group, so blind copies must not win: someone who
     * writes to us is not us, a message addressed to its own sender says
     * nothing, and one vote or a tie is no answer.
     */
    fun inferOwn(received: List<People>): String? {
        fun toSelf(p: People) = p.from != null && (p.to + p.cc).any { same(it) == same(p.from) }
        val usable = received.filterNot(::toSelf)
        val senders = usable.mapNotNull { it.from }.map(::same).toSet()
        val votes = usable.mapNotNull { (it.to + it.cc).singleOrNull() }.map(::same)
            .filter { it.isNotEmpty() && it !in senders }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }
        val best = votes.firstOrNull() ?: return null
        return best.key.takeIf { best.value >= 2 && best.value > (votes.getOrNull(1)?.value ?: 0) }
    }

    /**
     * Which of [candidates] (SIM first, then learned) this message was
     * addressed to. A SIM may still report an old number, so one that is not
     * among the recipients does not end the search.
     */
    fun ownAmong(recipients: List<String>, candidates: List<String>): String? =
        candidates.firstOrNull { own -> same(own).isNotEmpty() && recipients.any { same(it) == same(own) } }

    /**
     * Everyone else in the conversation: sender first, then To and Cc, without
     * [own] and without repeats. A received group message lists us too; when
     * we cannot tell which one we are, only the sender is returned, so our own
     * number never becomes a participant and a reply never goes to ourselves.
     */
    fun participants(from: String, to: List<String>, cc: List<String>, own: String?): List<String> {
        val others = to + cc
        val mine = own?.let(::same)?.takeIf(String::isNotEmpty)
        if (mine == null || others.none { same(it) == mine }) return listOf(from)
        return (listOf(from) + others.filter { same(it) != mine }).distinctBy(::same)
    }

    /**
     * True when a received message had several recipients and none is known to
     * be us: [participants] then names only the sender, so the user must be
     * told that others got it and that a reply will not reach them.
     */
    fun groupUnresolved(to: List<String>, cc: List<String>, own: String?): Boolean {
        val others = (to + cc).map(::same).distinct()
        return others.size > 1 && (own == null || same(own) !in others)
    }

    /** People of a message we sent, without ourselves in a group (a note to self stays). */
    fun sentTo(to: List<String>, own: String?): List<String> {
        val mine = own?.let(::same)?.takeIf(String::isNotEmpty)
        return to.filter { same(it) != mine }.ifEmpty { to }.distinctBy(::same)
    }

    /** Ids of one complete received message. */
    data class Stored(val tid: String, val messageId: String?, val rowId: Long = -1)

    /**
     * True when this finished download is a second copy. [stored] are the
     * complete messages with the same content location or the same Message-ID.
     *
     * OMA-TS-MMS_ENC-V1_3 table for M-Retrieve.conf, Message-ID: "This is an
     * unique reference assigned to the MM", which "SHALL be present"; so it
     * decides whenever both copies have one. X-Mms-Transaction-ID identifies
     * "the transaction that has been started by M-Notification.ind PDU" "or a
     * new transaction when deferred retrieval was requested": it is not the
     * message. Without a Message-ID it counts only together with the same
     * location. [tid] is null when the waiting row is already gone because the
     * first copy replaced it.
     */
    fun isRepeat(stored: List<Stored>, tid: String?, messageId: String?): Boolean = stored.any {
        if (messageId != null && it.messageId != null) it.messageId == messageId else tid == null || it.tid == tid
    }

    /**
     * The user deleted the message while it was downloading (issue #1014): its
     * waiting row is gone and no complete copy of it ([isRepeat]) took its
     * place. It must not come back. The message is kept when [stored] is null (the store did not
     * answer) and when [waitingRow] is negative: its waiting row could not be
     * written on arrival, so nobody ever deleted it.
     */
    fun deletedMeanwhile(waitingRow: Long, waitingRowGone: Boolean, stored: List<Stored>?, messageId: String?): Boolean =
        waitingRow >= 0 && waitingRowGone && stored != null && !isRepeat(stored, null, messageId)

    /**
     * Does a repeated download still owe the user an alert? The complete row
     * takes over the transaction id of its waiting row, and both exist only
     * when the process died between the store and the alert. A waiting row with
     * another id is a second announcement of a message already alerted.
     */
    fun alertStillOwed(stored: List<Stored>, tid: String?): Boolean = tid != null && stored.any { it.tid == tid }

    /** Only a definite failure may be sent again; "not confirmed" may have gone out. */
    fun mayResend(box: Int, type: Int, respSt: Int?): Boolean =
        box == CarrierSmsHistoryMapper.MESSAGE_TYPE_FAILED && type == 128 && !MmsWire.isUnconfirmedRespStatus(respSt)

    /** Negative resp_st marker of a waiting incoming row (m_type=130) whose download failed (retryable). */
    const val DOWNLOAD_FAILED_RESP = -1
    /** Negative resp_st marker of a waiting incoming row (m_type=130) whose carrier reported the message permanently gone. */
    const val DOWNLOAD_PERMANENTLY_UNAVAILABLE_RESP = -2

    /**
     * Stored rows that already carry an announced message; arguments: transaction
     * id, content location, SIM, content location. SQL needs the column's real
     * name, resp_st: with the constant's name (RESPONSE_STATUS) the provider
     * returned nothing and every repeated announcement became a second message.
     */
    const val KNOWN_ANNOUNCEMENT =
        "m_type IN (130,132) AND ((tr_id=? AND (ct_l=? OR (m_type=130 AND resp_st=$DOWNLOAD_PERMANENTLY_UNAVAILABLE_RESP))) OR (sub_id=? AND ct_l=?))"

    /** Only a waiting row can be a failed download; on a sent row a negative resp_st means "unconfirmed". */
    fun downloadFailed(type: Int, respSt: Int?): Boolean = type == 130 && (respSt == DOWNLOAD_FAILED_RESP || respSt == DOWNLOAD_PERMANENTLY_UNAVAILABLE_RESP)

    fun downloadPermanentlyUnavailable(type: Int, respSt: Int?): Boolean = type == 130 && respSt == DOWNLOAD_PERMANENTLY_UNAVAILABLE_RESP

    /**
     * Outbox rows whose result is lost: not handed over by this process (it
     * was restarted), or without an answer for [RESULT_WINDOW_MS].
     */
    fun abandoned(outbox: List<Long>, startedMono: Map<Long, Long>, nowMono: Long): List<Long> =
        outbox.filter { row -> startedMono[row]?.let { nowMono - it >= RESULT_WINDOW_MS } ?: true }

    /** Power-of-two decode step that keeps the decoded long edge within [LONG_EDGE]. */
    fun sampleSize(width: Int, height: Int): Int {
        var s = 1; while (maxOf(width, height) / s > LONG_EDGE) s *= 2
        return s
    }

    private const val LONG_EDGE = 1600
    private val EDGES = listOf(1200, 800, 480, 320)
    private val QUALITIES = listOf(85, 70, 50, 30)

    /**
     * Best picture within [cap] bytes: quality goes down first, then size.
     * [scaled] makes the picture with that long edge once and returns its
     * encoder. Null when even the smallest does not fit.
     */
    fun fit(cap: Int, longEdge: Int, scaled: (edge: Int) -> (quality: Int) -> ByteArray): ByteArray? =
        (listOf(minOf(longEdge, LONG_EDGE)) + EDGES.filter { it < longEdge }).firstNotNullOfOrNull { edge ->
            val encode = scaled(edge)
            QUALITIES.firstNotNullOfOrNull { q -> encode(q).takeIf { it.size <= cap } }
        }
}
