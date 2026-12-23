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
}
