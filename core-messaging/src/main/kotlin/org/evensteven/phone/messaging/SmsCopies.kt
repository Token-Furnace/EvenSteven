package org.evensteven.phone.messaging

/**
 * One short text can reach a voip.ms line twice: as SIP MESSAGE (RFC 3428)
 * and as a webhook post in the mailbox. Either copy may come first and either
 * may never come, so the first one is stored and shown at once and the second
 * one is recognised here.
 *
 * The two copies share no id. They are paired one to one: same line, other
 * way of arrival, same sender, same text, and a time that fits. A stored text
 * that already has its second copy is never used again, so two equal texts
 * sent one after the other stay two. When in doubt the text is shown twice:
 * that is a nuisance, a lost text is not acceptable.
 */
class SmsCopies(private val rows: Rows) {
    enum class Way { SIP, MAILBOX }

    /** [timestampMs]: for [Way.SIP] when it reached the phone, for [Way.MAILBOX] when voip.ms got it. */
    data class Row(val id: String, val remoteAddress: String, val body: String, val timestampMs: Long)

    /** Kept with the stored messages, so that pairs survive an app restart. */
    interface Rows {
        /** Incoming short texts of this line that came by [way] and have no second copy yet, oldest first. */
        fun unpaired(accountId: String, way: Way, fromMs: Long, toMs: Long): List<Row>

        /** The stored text of this line whose second copy has this id. */
        fun pairedWith(accountId: String, copyId: String): Row?
        fun pair(rowId: String, copyId: String)
    }

    /**
     * True: this text is already stored from the other way; the pair is now recorded and nothing is to be
     * stored or announced. With [record] false nothing is written and the answer may change until it is.
     */
    fun isSecondCopy(
        accountId: String, way: Way, id: String, peer: String, text: String, timeMs: Long, record: Boolean = true,
    ): Boolean {
        // #1114: a blank arrival is a placeholder row for a text-less user
        // message (or one empty piece of a long text), never a duplicate to
        // pair away. Every blank arrival keeps its own row so the gap shows.
        if (text.isBlank()) return false
        // SIP comes after voip.ms got the text, never before: only the phone's clock may be somewhat behind.
        val (other, times) = when (way) {
            Way.SIP -> Way.MAILBOX to timeMs - MAX_SIP_DELAY_MS..timeMs + CLOCK_DIFFERENCE_MS
            Way.MAILBOX -> Way.SIP to timeMs - CLOCK_DIFFERENCE_MS..timeMs + MAX_SIP_DELAY_MS
        }
        fun fits(row: Row) = row.timestampMs in times && samePeer(row.remoteAddress, peer) && sameText(row.body, text)
        // The same second copy again. An engine may use a SIP id again for a later text, so everything else must fit too.
        if (rows.pairedWith(accountId, id)?.let(::fits) == true) return true
        val first = rows.unpaired(accountId, other, times.first, times.last).firstOrNull(::fits) ?: return false
        if (record) rows.pair(first.id, id)
        return true
    }

    private fun sameText(a: String, b: String) = plain(a) == plain(b)

    /** A line end may be written differently on the two ways. */
    private fun plain(text: String) = text.replace("\r\n", "\n").trim()

    private fun samePeer(a: String, b: String): Boolean = peerKey(a) == peerKey(b)

    /** Short codes and names are no phone numbers; they are compared without host and plus sign. */
    private fun peerKey(address: String): String = NanpNumber.digits(address)
        ?: VoipMessageThreading.normalizeRemoteAddress(address).substringBefore('@').removePrefix("+").lowercase()

    companion object {
        const val MAX_SIP_DELAY_MS = 10 * 60_000L
        const val CLOCK_DIFFERENCE_MS = 2 * 60_000L
    }
}
