package org.evensteven.phone.messaging

/** Which mailbox a port reads ([key], not the secret address itself) and the line's ten-digit [number], null when it has none. */
data class MailboxIdentity(val key: String, val number: String?)

/**
 * How far a line has read its mailbox. The [cursor] means something only in the mailbox [key]:
 * another mailbox is read from its start, however the line got it (switch, restored backup).
 *
 * Texts for another number are passed over. When the first one is met, [passedOverFor] keeps the
 * line's number at that time and [resumeAt] the cursor before it. Once the line has another number,
 * reading goes on from there: the passed-over texts may be its own. Not from the start, and not
 * for any other change: texts that the user deleted since would come back.
 */
data class MailboxPlace(
    val key: String = "",
    val cursor: String = "",
    val passedOverFor: String? = null,
    val resumeAt: String = "",
    /** Wall time of the last poll that reached the mailbox; 0 = never. */
    val lastOkMs: Long = 0,
    /**
     * When a gap longer than the server's retention was first seen;
     * 0 = none. Sticky until the mailbox itself changes ([openedAs]
     * starts a fresh place): texts that expired during the gap are
     * gone, and a later successful poll must not un-warn (#1142).
     */
    val gapAtMs: Long = 0,
) {
    /** The place to start a pass over [mailbox] from. */
    fun openedAs(mailbox: MailboxIdentity): MailboxPlace = when {
        mailbox.key != key -> MailboxPlace(key = mailbox.key)
        // Without a number nothing is read, so nothing is decided yet.
        passedOverFor == null || mailbox.number == null || mailbox.number == passedOverFor -> this
        else -> MailboxPlace(key = key, cursor = resumeAt)
    }

    /** A text for another number is in the page after [cursor], read for [number]. */
    fun passedOver(number: String?): MailboxPlace =
        if (passedOverFor != null || number == null) this else copy(passedOverFor = number, resumeAt = cursor)

    /** A poll reached the mailbox at [nowMs]; a gap since [lastOkMs] over the retention warns once. */
    fun polledOk(nowMs: Long): MailboxPlace {
        val gap = if (gapAtMs == 0L && lastOkMs > 0 && nowMs - lastOkMs > GAP_WARN_MS) nowMs else gapAtMs
        return copy(lastOkMs = nowMs, gapAtMs = gap)
    }

    /** A poll did not reach the mailbox; warn once the silence passes the retention. */
    fun pollFailed(nowMs: Long): MailboxPlace =
        if (gapAtMs == 0L && lastOkMs > 0 && nowMs - lastOkMs > GAP_WARN_MS) copy(gapAtMs = nowMs) else this

    companion object {
        /**
         * How long the mailbox may be silent before texts on it start
         * expiring unheard: the ntfy default retention (12 h for
         * messages; see NtfyMailboxPort's attachment note). If our
         * server keeps entries longer, this only warns early.
         */
        const val GAP_WARN_MS = 12L * 3_600_000L
    }
}
