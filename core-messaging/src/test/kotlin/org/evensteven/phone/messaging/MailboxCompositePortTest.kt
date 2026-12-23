package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessageStatus
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MailboxCompositePortTest {

    private class FakePort(
        var page: ProviderFetch = ProviderFetch.Unavailable("direct_no_fetch"),
        var mediaBytes: ByteArray? = null,
        var outcome: ProviderSendOutcome = ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED),
        var retries: Boolean = false,
        var wake: Boolean = false,
    ) : ProviderMessagePort {
        val cursors = mutableListOf<String>()
        val wakeEndpoints = mutableListOf<String>()
        val sentRefs = mutableListOf<String>()

        override fun fetch(cursor: String): ProviderFetch {
            cursors += cursor
            return page
        }

        override fun media(ref: String): ByteArray? = mediaBytes

        override fun send(message: ProviderOutgoing): ProviderSendOutcome {
            sentRefs += message.clientRef
            return outcome
        }

        override fun wakeAt(endpoint: String): Boolean {
            wakeEndpoints += endpoint
            return wake
        }

        override val retriesNoAnswer: Boolean get() = retries
    }

    private class FakeStore : ProviderMessageStore {
        override fun announce(message: ProviderIncoming) = Unit
        private var savedCursor = ""
        private var history = false
        val messages = linkedMapOf<String, ProviderIncoming>()
        val statuses = mutableMapOf<String, VoipMessageStatus>()

        override fun cursor(): String = savedCursor
        override fun saveCursor(cursor: String) {
            savedCursor = cursor
        }

        override fun historyDone(): Boolean = history
        override fun markHistoryDone() {
            history = true
        }

        override fun addIncoming(message: ProviderIncoming, firstSync: Boolean): Boolean {
            if (message.providerId in messages) return false
            messages[message.providerId] = message
            return true
        }

        override fun status(clientRef: String): VoipMessageStatus? = statuses[clientRef]
        override fun setStatus(clientRef: String, status: VoipMessageStatus, errorDetail: String) {
            statuses[clientRef] = status
        }

        override fun unanswered(): List<ProviderOutgoing> = emptyList()
        override fun missingMedia(): List<ProviderMediaRef> = emptyList()
        override fun saveMedia(ref: String, bytes: ByteArray) = Unit
    }

    private fun incoming(id: String) =
        ProviderIncoming("mailbox:$id", "2265550100", 1L, "text $id", emptyList())

    private fun page(cursor: String, vararg messages: ProviderIncoming) =
        ProviderFetch.Page(messages.toList(), emptyList(), cursor, more = false)

    @Test
    fun fetchMergesTokenAndMailboxDedupesByProviderIdAndReturnsMailboxCursor() {
        val token = FakePort(page = page("token-cursor", incoming("1"), incoming("2")))
        val mailbox = FakePort(page = page("ntfy-9", incoming("2"), incoming("3")))
        val composite = MailboxCompositePort(token, mailbox)
        val result = composite.fetch("start") as ProviderFetch.Page
        assertEquals(listOf("mailbox:1", "mailbox:2", "mailbox:3"), result.incoming.map { it.providerId })
        assertEquals("ntfy-9", result.cursor)
        assertFalse(result.more)
        assertEquals(listOf("start"), token.cursors)
        assertEquals(listOf("start"), mailbox.cursors)
    }

    @Test
    fun fetchWithTokenUnavailableReturnsMailboxPage() {
        val token = FakePort(page = ProviderFetch.Unavailable("direct_no_fetch"))
        val mailbox = FakePort(page = page("ntfy-1", incoming("1")))
        val result = MailboxCompositePort(token, mailbox).fetch("") as ProviderFetch.Page
        assertEquals(listOf("mailbox:1"), result.incoming.map { it.providerId })
        assertEquals("ntfy-1", result.cursor)
    }

    @Test
    fun fetchWithMailboxUnavailableReturnsUnavailable() {
        val token = FakePort(page = page("token-cursor", incoming("1")))
        val mailbox = FakePort(page = ProviderFetch.Unavailable("mailbox_unreachable"))
        val result = MailboxCompositePort(token, mailbox).fetch("c0")
        assertEquals(ProviderFetch.Unavailable("mailbox_unreachable"), result)
    }

    @Test
    fun sendWakeAndRetriesDelegateToTokenPortUnchanged() {
        val token = FakePort(
            outcome = ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED),
            retries = false,
            wake = true,
        )
        val mailbox = FakePort(outcome = ProviderSendOutcome.Answered(ProviderStatus.REFUSED))
        val composite = MailboxCompositePort(token, mailbox)
        val message = ProviderOutgoing("ref-1", "2265550100", "hello", emptyList())
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED), composite.send(message))
        assertEquals(listOf("ref-1"), token.sentRefs)
        assertTrue(mailbox.sentRefs.isEmpty())
        assertTrue(composite.wakeAt("https://push.example"))
        assertEquals(listOf("https://push.example"), token.wakeEndpoints)
        assertFalse(composite.retriesNoAnswer)
    }

    @Test
    fun mediaPrefersTokenThenFallsBackToMailbox() {
        val token = FakePort(mediaBytes = byteArrayOf(1))
        val mailbox = FakePort(mediaBytes = byteArrayOf(2))
        assertArrayEquals(byteArrayOf(1), MailboxCompositePort(token, mailbox).media("ref"))
        token.mediaBytes = null
        assertArrayEquals(byteArrayOf(2), MailboxCompositePort(token, mailbox).media("ref"))
    }

    @Test
    fun syncStoresMailboxIncomingOnceAndReusesPersistedCursorAfterRebuild() {
        val store = FakeStore()
        val token = FakePort(page = ProviderFetch.Unavailable("direct_no_fetch"))
        val mailbox = FakePort(page = page("ntfy-1", incoming("1"), incoming("1")))
        val first = ProviderMessageSync(MailboxCompositePort(token, mailbox), store)
        first.run()
        assertEquals(setOf("mailbox:1"), store.messages.keys)
        assertEquals("ntfy-1", store.cursor())
        mailbox.page = page("ntfy-2", incoming("1"), incoming("2"))
        val rebuilt = ProviderMessageSync(MailboxCompositePort(token, mailbox), store)
        val added = rebuilt.run().added.map { it.providerId }
        assertEquals(listOf("mailbox:2"), added)
        assertEquals(listOf("", "ntfy-1"), mailbox.cursors)
        assertEquals("ntfy-2", store.cursor())
    }

    @Test
    fun tokenOnlyPortFetchesNothingAndDoesNotCrashSync() {
        val store = FakeStore()
        val token = FakePort(page = ProviderFetch.Unavailable("direct_no_fetch"))
        val result = ProviderMessageSync(token, store).run()
        assertEquals("direct_no_fetch", result.unavailable)
        assertTrue(store.messages.isEmpty())
        assertEquals("", store.cursor())
    }

    @Test
    fun `a text for another number is reported through the composite`() {
        val mailbox = FakePort(page = ProviderFetch.Page(emptyList(), emptyList(), "n1", otherNumber = true))
        assertTrue((MailboxCompositePort(FakePort(), mailbox).fetch("") as ProviderFetch.Page).otherNumber)
    }
}
