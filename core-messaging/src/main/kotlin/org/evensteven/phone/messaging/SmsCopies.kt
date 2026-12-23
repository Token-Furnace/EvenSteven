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

        /** The stored text whose second copy has this id. */
        fun pairedWith(copyId: String): Row?
        fun pair(rowId: String, copyId: String)
    }

    /** True: this text is already stored from the other way; the pair is now recorded and nothing is to be stored or announced. */
    fun isSecondCopy(accountId: String, way: Way, id: String, peer: String, text: String, timeMs: Long): Boolean {
        // The same second copy again. SIP ids are only as unique as the engine makes them, so the text must fit too.
        rows.pairedWith(id)?.let { if (sameText(it.body, text)) return true }
        // SIP comes after voip.ms got the text, never before: only the phone's clock may be somewhat behind.
        val first = when (way) {
            Way.SIP -> rows.unpaired(accountId, Way.MAILBOX, timeMs - MAX_SIP_DELAY_MS, timeMs + CLOCK_DIFFERENCE_MS)
            Way.MAILBOX -> rows.unpaired(accountId, Way.SIP, timeMs - CLOCK_DIFFERENCE_MS, timeMs + MAX_SIP_DELAY_MS)
        }.firstOrNull { samePeer(it.remoteAddress, peer) && sameText(it.body, text) } ?: return false
        rows.pair(first.id, id)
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
