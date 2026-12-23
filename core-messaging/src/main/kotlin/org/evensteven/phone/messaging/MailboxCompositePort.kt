package org.evensteven.phone.messaging

/**
 * One line that sends through the voip.ms token port and receives through
 * the ntfy mailbox port. Sending, wake-up and the no-retry rule stay with
 * the token port untouched; fetching merges both ports' incoming messages,
 * deduped by provider id, and reports the mailbox cursor so the caller's
 * persisted cursor is the ntfy `since=` id. [tokenPort] cannot fetch in
 * production (it answers Unavailable), so its incoming list is normally
 * empty. Media goes to the token port first and falls back to the mailbox
 * port, which is the one that can fetch voip.ms picture links.
 */
class MailboxCompositePort(
    private val tokenPort: ProviderMessagePort,
    private val mailboxPort: ProviderMessagePort,
) : ProviderMessagePort {

    override fun fetch(cursor: String): ProviderFetch {
        val fromMailbox = mailboxPort.fetch(cursor)
        if (fromMailbox !is ProviderFetch.Page) return fromMailbox
        val fromToken = tokenPort.fetch(cursor) as? ProviderFetch.Page
        val seen = HashSet<String>()
        val incoming = mutableListOf<ProviderIncoming>()
        fun addAll(messages: List<ProviderIncoming>) {
            for (message in messages) {
                if (seen.add(message.providerId)) incoming += message
            }
        }
        fromToken?.let { addAll(it.incoming) }
        addAll(fromMailbox.incoming)
        val statuses = fromToken?.statuses.orEmpty() + fromMailbox.statuses
        return ProviderFetch.Page(incoming, statuses, fromMailbox.cursor, more = fromMailbox.more, otherNumber = fromMailbox.otherNumber)
    }

    override fun media(ref: String): ByteArray? =
        tokenPort.media(ref)?.takeIf { it.isNotEmpty() } ?: mailboxPort.media(ref)

    override fun send(message: ProviderOutgoing): ProviderSendOutcome = tokenPort.send(message)

    override fun wakeAt(endpoint: String): Boolean = tokenPort.wakeAt(endpoint)

    override val retriesNoAnswer: Boolean get() = tokenPort.retriesNoAnswer

    /** [fetch] takes and returns the mailbox's cursor. */
    override val cursorScope: String get() = mailboxPort.cursorScope

    override val mailbox: MailboxIdentity? get() = mailboxPort.mailbox
}
