package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessageStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * J4b dedup / persist-before-ack / honest-status pins for the provider
 * sync pass (Steve acceptance cases 2-4 applied to the relay/direct
 * ports, plus the no-silent-failure status rules): a repeated inbound
 * provider id is stored and announced once, identical text under a
 * different scoped id is a new message, the same id on a different
 * line (its own store instance) is not a duplicate, duplicate receipts
 * are idempotent, and stale/out-of-order receipts never regress a
 * settled state.
 *
 * Scoping note: ProviderMessageSync is per-line; production scoping of
 * the inbound id to provider/account/line happens in
 * ProviderMessageService.incomingId (account-scoped) and in the relay
 * primary key (did, id). The two-stores test below pins the sync-level
 * half of that contract; the relay half is pinned in
 * scripts/test_voipms_relay_j4b_dedup.py.
 */
class ProviderMessageSyncJ4bTest {

    private open class FakePort : ProviderMessagePort {
        val pages = ArrayDeque<ProviderFetch>()
        val cursors = mutableListOf<String>()
        val sent = mutableListOf<String>()
        var outcome: ProviderSendOutcome = ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED)
        var mediaBytes: ByteArray? = byteArrayOf(1, 2)

        override fun fetch(cursor: String): ProviderFetch {
            cursors += cursor
            return pages.removeFirstOrNull() ?: ProviderFetch.Page(emptyList(), emptyList(), cursor)
        }

        override fun media(ref: String) = mediaBytes
        override fun send(message: ProviderOutgoing) = outcome.also { sent += message.clientRef }
    }

    private class FakeStore(private var saved: String = "c0") : ProviderMessageStore {
        val messages = linkedMapOf<String, ProviderIncoming>()
        val statuses = mutableMapOf<String, VoipMessageStatus>()
        val outbox = mutableMapOf<String, ProviderOutgoing>()
        val media = mutableMapOf<String, ByteArray?>()
        /** Ordered mutating calls, to pin persist-before-cursor-advance. */
        val ops = mutableListOf<String>()
        val setStatusCalls = mutableListOf<Pair<String, VoipMessageStatus>>()
        val reasons = mutableListOf<String>()
        override fun setStatus(clientRef: String, status: VoipMessageStatus, reason: String) {
            reasons += reason
            setStatus(clientRef, status)
        }
        private var history = saved.isNotEmpty()

        override fun cursor() = saved
        override fun saveCursor(cursor: String) {
            ops += "cursor:$cursor"
            saved = cursor
        }

        override fun historyDone() = history
        override fun markHistoryDone() {
            history = true
        }

        override fun addIncoming(message: ProviderIncoming, firstSync: Boolean): Boolean {
            if (message.providerId in messages) return false
            ops += "add:${message.providerId}"
            messages[message.providerId] = message
            message.media.forEach { media[it.ref] = null }
            return true
        }

        override fun status(clientRef: String) = statuses[clientRef]
        override fun setStatus(clientRef: String, status: VoipMessageStatus) {
            setStatusCalls += clientRef to status
            statuses[clientRef] = status
        }

        override fun unanswered() =
            outbox.values.filter { statuses[it.clientRef] == VoipMessageStatus.SENDING }

        override fun missingMedia() =
            media.filterValues { it == null }.keys.map { ProviderMediaRef(it, "image/jpeg") }

        override fun saveMedia(ref: String, bytes: ByteArray) {
            media[ref] = bytes
        }

        fun queue(ref: String) {
            outbox[ref] = ProviderOutgoing(ref, "2265550100", "hello", emptyList())
            statuses[ref] = VoipMessageStatus.SENDING
        }
    }

    private val port = FakePort()
    private val store = FakeStore()
    private val sync = ProviderMessageSync(port, store)

    private fun incoming(id: String, text: String = "text $id", at: Long = 1L) =
        ProviderIncoming(id, "2265550100", at, text, emptyList())

    private fun page(cursor: String, vararg messages: ProviderIncoming, more: Boolean = false) =
        ProviderFetch.Page(messages.toList(), emptyList(), cursor, more)

    private fun reportStatus(ref: String, status: ProviderStatus, reason: String = "") {
        port.pages += ProviderFetch.Page(
            emptyList(), listOf(ProviderStatusChange(ref, status, reason)), "c-${status.name.lowercase()}"
        )
        sync.run()
    }

    // Steve case 3: identical text, different provider ids -> two messages.
    // Never dedup by body/timestamp alone.
    @Test
    fun `same text with different provider ids is two messages`() {
        port.pages += page("c1", incoming("1", text = "identical", at = 5L))
        port.pages += page("c2", incoming("2", text = "identical", at = 5L))

        assertEquals(listOf("1"), sync.run().added.map { it.providerId })
        assertEquals(listOf("2"), sync.run().added.map { it.providerId })
        assertEquals(2, store.messages.size)
        assertEquals(listOf("identical", "identical"), store.messages.values.map { it.text })
    }

    // Steve case 4 (sync seam): the same provider id arriving on a
    // different line is stored there too, because each line syncs
    // against its own store (production ids are account-scoped).
    @Test
    fun `same provider id on another line is not a duplicate`() {
        val otherStore = FakeStore()
        val otherSync = ProviderMessageSync(port, otherStore)
        port.pages += page("c1", incoming("42", text = "hi"))
        port.pages += page("c1", incoming("42", text = "hi"))

        assertEquals(listOf("42"), sync.run().added.map { it.providerId })
        assertEquals(listOf("42"), otherSync.run().added.map { it.providerId })
        assertEquals(setOf("42"), store.messages.keys)
        assertEquals(setOf("42"), otherStore.messages.keys)
    }

    // Steve case 2 (restart half) + lost-ACK redelivery: a fresh sync
    // instance over the same persisted store recognises the replayed
    // id even when its timestamp was rewritten, and does not announce
    // a second time.
    @Test
    fun `replayed id with a new timestamp after restart adds and announces nothing`() {
        port.pages += page("c1", incoming("7", text = "hi", at = 100L))
        assertEquals(listOf("7"), sync.run().added.map { it.providerId })

        val restarted = ProviderMessageSync(port, store)
        port.pages += page("c2", incoming("7", text = "hi", at = 999_999L))
        val replay = restarted.run()

        assertTrue(replay.added.isEmpty())
        assertEquals(1, store.messages.size)
        assertEquals(100L, store.messages.getValue("7").timestampMs)
    }

    // Persist-before-ack (sync seam): the cursor advances only after
    // the page's messages are stored, so a crash/redelivery replays
    // the page into the idempotent store instead of skipping it.
    @Test
    fun `cursor is saved only after the page is stored`() {
        port.pages += page("c1", incoming("1"))

        sync.run()

        assertEquals(listOf("add:1", "cursor:c1"), store.ops)
    }

    // Duplicate receipts: the same status reported repeatedly is one
    // transition; repeats are acked (cursor advances) without
    // re-applying the status.
    @Test
    fun `repeated status reports are idempotent`() {
        store.queue("r1")

        reportStatus("r1", ProviderStatus.ACCEPTED)
        reportStatus("r1", ProviderStatus.ACCEPTED)
        reportStatus("r1", ProviderStatus.ACCEPTED)

        assertEquals(VoipMessageStatus.SENT, store.status("r1"))
        assertEquals(listOf("r1" to VoipMessageStatus.SENT), store.setStatusCalls)
    }

    // Stale/out-of-order receipts must not regress settled state.
    // The FAILED and UNKNOWN-after-SENT expectations are the J4b fix in
    // ProviderMessageSync.apply: on origin/main both regress.
    @Test
    fun `stale accepted after an explicit failure does not resurrect the message`() {
        store.queue("r1")
        reportStatus("r1", ProviderStatus.REFUSED)
        assertEquals(VoipMessageStatus.FAILED, store.status("r1"))
        // Isolate apply() stale-report semantics from run()'s
        // deliver-first pass over the queued row (lead fix, J4b verify).
        store.setStatusCalls.clear()

        reportStatus("r1", ProviderStatus.ACCEPTED)

        assertEquals(VoipMessageStatus.FAILED, store.status("r1"))
        assertEquals(emptyList<Pair<String, VoipMessageStatus>>(), store.setStatusCalls)
    }

    @Test
    fun `a carrier's undelivered shows as not confirmed, then failed, and a receipt wins`() {
        store.queue("r1")
        reportStatus("r1", ProviderStatus.ACCEPTED)
        reportStatus("r1", ProviderStatus.UNKNOWN, "undelivered")
        assertEquals(VoipMessageStatus.UNKNOWN, store.status("r1"))
        reportStatus("r1", ProviderStatus.REFUSED, "undelivered")
        assertEquals(VoipMessageStatus.FAILED, store.status("r1"))
        assertEquals(listOf("undelivered", "undelivered"), store.reasons)
        reportStatus("r1", ProviderStatus.DELIVERED)
        assertEquals(VoipMessageStatus.DELIVERED, store.status("r1"))
    }

    @Test
    fun `ambiguous unknown after a proven acceptance does not regress sent`() {
        store.queue("r1")
        reportStatus("r1", ProviderStatus.ACCEPTED)
        assertEquals(VoipMessageStatus.SENT, store.status("r1"))

        reportStatus("r1", ProviderStatus.UNKNOWN)

        assertEquals(VoipMessageStatus.SENT, store.status("r1"))
        assertEquals(listOf("r1" to VoipMessageStatus.SENT), store.setStatusCalls)
    }

    @Test
    fun `any stale report after delivered keeps delivered`() {
        store.queue("r1")
        reportStatus("r1", ProviderStatus.DELIVERED)
        assertEquals(VoipMessageStatus.DELIVERED, store.status("r1"))
        // Isolate apply() stale-report semantics from run()'s
        // deliver-first pass over the queued row (lead fix, J4b verify).
        store.setStatusCalls.clear()

        reportStatus("r1", ProviderStatus.ACCEPTED)
        reportStatus("r1", ProviderStatus.REFUSED)
        reportStatus("r1", ProviderStatus.UNKNOWN)

        assertEquals(VoipMessageStatus.DELIVERED, store.status("r1"))
        assertEquals(emptyList<Pair<String, VoipMessageStatus>>(), store.setStatusCalls)
    }

    // Reconciliation is not regression: UNKNOWN may still be resolved
    // by a later carrier/provider confirmation.
    @Test
    fun `unknown reconciles to a later delivered report`() {
        store.queue("r1")
        // Prime UNKNOWN directly: run()'s deliver-first pass would apply
        // the fake port's ACCEPTED outcome before the UNKNOWN report,
        // and the J4b guard then (correctly) refuses UNKNOWN-after-SENT.
        // The pin here is UNKNOWN -> DELIVERED reconciliation in apply().
        store.statuses["r1"] = VoipMessageStatus.UNKNOWN
        store.setStatusCalls.clear()
        assertEquals(VoipMessageStatus.UNKNOWN, store.status("r1"))

        reportStatus("r1", ProviderStatus.DELIVERED)

        assertEquals(VoipMessageStatus.DELIVERED, store.status("r1"))
    }

    // Inbox reconcile bound: one sync pass fetches at most MAX_PAGES
    // pages, then resumes from the saved cursor on the next pass.
    // An always-more port must not spin a single pass forever.
    @Test
    fun `one pass is bounded to twenty pages and then resumes`() {
        val endless = object : FakePort() {
            var fetches = 0

            override fun fetch(cursor: String): ProviderFetch {
                fetches++
                val next = "c$fetches"
                return ProviderFetch.Page(
                    listOf(incoming("id-$fetches")), emptyList(), next, more = true
                )
            }
        }
        val boundedStore = FakeStore()
        val bounded = ProviderMessageSync(endless, boundedStore)

        val first = bounded.run()

        assertEquals(20, endless.fetches)
        assertEquals(20, first.added.size)
        assertEquals("c20", boundedStore.cursor())

        bounded.run()

        assertEquals(40, endless.fetches)
        assertEquals("c40", boundedStore.cursor())
        assertEquals(40, boundedStore.messages.size)
    }
}
