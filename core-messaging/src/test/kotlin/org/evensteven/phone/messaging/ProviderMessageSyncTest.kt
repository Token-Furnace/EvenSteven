package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessageStatus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderMessageSyncTest {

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
        val details = mutableMapOf<String, String>()
        val errors = mutableMapOf<String, String>()
        val outbox = mutableMapOf<String, ProviderOutgoing>()
        val media = mutableMapOf<String, ByteArray?>()

        override fun cursor() = saved
        override fun saveCursor(cursor: String) { saved = cursor }
        private var history = saved.isNotEmpty()
        override fun historyDone() = history
        override fun markHistoryDone() { history = true }
        override fun hasIncoming(providerId: String) = providerId in messages
        override fun addIncoming(message: ProviderIncoming, firstSync: Boolean): Boolean {
            if (message.providerId in messages) return false
            messages[message.providerId] = message
            message.media.forEach { media[it.ref] = null }
            return true
        }
        override fun status(clientRef: String) = statuses[clientRef]
        override fun setStatus(clientRef: String, status: VoipMessageStatus, errorDetail: String) {
            statuses[clientRef] = status
            details[clientRef] = errorDetail
            errors[clientRef] = errorDetail
        }
        val announced = mutableListOf<String>()
        override fun announce(message: ProviderIncoming) { announced += message.providerId }
        var otherNumbers = 0
        override fun otherNumberSeen() { otherNumbers++ }
        override fun unanswered() = outbox.values.filter { statuses[it.clientRef] == VoipMessageStatus.SENDING }
        override fun missingMedia() = media.filterValues { it == null }.keys.map { ProviderMediaRef(it, "image/jpeg") }
        override fun saveMedia(ref: String, bytes: ByteArray) { media[ref] = bytes }
        fun queue(ref: String) {
            outbox[ref] = ProviderOutgoing(ref, "2265550100", "hello", emptyList())
            statuses[ref] = VoipMessageStatus.SENDING
        }
    }

    private val port = FakePort()
    private val store = FakeStore()
    private val sync = ProviderMessageSync(port, store)

    @Test
    fun aTextThatCannotBeStoredDoesNotAdvanceTheCursor() {
        val kept = FakeStore()
        val refusing = object : ProviderMessageStore by kept {
            override fun addIncoming(message: ProviderIncoming, firstSync: Boolean): Boolean = error("not stored")
        }
        port.pages += page("c1", incoming("m1"))
        assertTrue(runCatching { ProviderMessageSync(port, refusing).run() }.isFailure)
        assertEquals("c0", kept.cursor())
    }

    @Test
    fun `a stored text is announced even when the pass breaks off after it`() {
        val broken = object : FakePort() {
            override fun fetch(cursor: String): ProviderFetch = if (cursor == "c1") error("gone") else super.fetch(cursor)
        }
        broken.pages += page("c1", incoming("m1"), more = true)
        runCatching { ProviderMessageSync(broken, store).run() }
        assertEquals(listOf("m1"), store.announced)
    }

    @Test
    fun `a text is announced before its pictures are fetched, and only once`() {
        val slow = object : FakePort() {
            override fun media(ref: String): ByteArray? = error("no picture before the notice: ${store.announced}")
        }
        slow.pages += page("c1", incoming("m1", "p1"))
        slow.pages += page("c1", incoming("m1", "p1"))
        val failure = runCatching { ProviderMessageSync(slow, store).run() }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().endsWith("[m1]"))
        runCatching { ProviderMessageSync(slow, store).run() }
        assertEquals(listOf("m1"), store.announced)
    }

    @Test
    fun `history from before the line was connected is not announced`() {
        val fresh = FakeStore(saved = "")
        port.pages += page("c1", incoming("old"))
        ProviderMessageSync(port, fresh).run()
        assertEquals(emptyList<String>(), fresh.announced)
    }

    private fun incoming(id: String, vararg media: String) =
        ProviderIncoming(id, "2265550100", 1L, "text $id", media.map { ProviderMediaRef(it, "image/png") })

    private fun page(cursor: String, vararg messages: ProviderIncoming, more: Boolean = false) =
        ProviderFetch.Page(messages.toList(), emptyList(), cursor, more)

    @Test
    fun `a line that changes between mailbox and relay shows no text twice`() {
        port.pages += page("n1", incoming("mailbox:7"), incoming("mailbox-unreadable:n1"))
        port.pages += page("ab12-9", incoming("7"), incoming("8"))
        port.pages += page("n2", incoming("mailbox:8"), incoming("mailbox:9"))
        assertEquals(listOf("mailbox:7", "mailbox-unreadable:n1"), sync.run().added.map { it.providerId })
        assertEquals("now the relay", listOf("8"), sync.run().added.map { it.providerId })
        assertEquals("the mailbox again", listOf("mailbox:9"), sync.run().added.map { it.providerId })
        assertEquals(4, store.messages.size)
    }

    @Test
    fun `a message delivered twice is stored and announced once`() {
        port.pages += page("c1", incoming("1"))
        port.pages += page("c2", incoming("1"), incoming("2"))
        assertEquals(listOf("1"), sync.run().added.map { it.providerId })
        assertEquals(listOf("2"), sync.run().added.map { it.providerId })
        assertEquals(listOf("c0", "c1"), port.cursors)
    }

    @Test
    fun `everything missed while offline arrives page by page`() {
        port.pages += page("c1", incoming("1"), more = true)
        port.pages += page("c2", incoming("2"))
        assertEquals(listOf("1", "2"), sync.run().added.map { it.providerId })
        assertEquals("c2", store.cursor())
    }

    @Test
    fun `an unavailable service keeps the cursor and says why`() {
        port.pages += page("c1", incoming("1"), more = true)
        port.pages += ProviderFetch.Unavailable("http_503")
        val result = sync.run()
        assertEquals("http_503", result.unavailable)
        assertEquals(1, result.added.size)
        assertEquals("c1", store.cursor())
    }

    @Test
    fun `the first sync brings history without announcing it`() {
        val fresh = FakeStore(saved = "")
        port.pages += page("c1", incoming("1"))
        assertTrue(ProviderMessageSync(port, fresh).run().added.isEmpty())
        assertEquals(setOf("1"), fresh.messages.keys)
    }

    @Test
    fun `an interrupted or very long first sync is still history`() {
        val fresh = FakeStore(saved = "")
        port.pages += ProviderFetch.Page(listOf(incoming("1")), emptyList(), "c1", more = true)
        port.pages += ProviderFetch.Unavailable("network")
        ProviderMessageSync(port, fresh).run()
        for (n in 2..21) port.pages += ProviderFetch.Page(listOf(incoming("$n")), emptyList(), "c$n", more = true)
        assertTrue(ProviderMessageSync(port, fresh).run().added.isEmpty())
        port.pages += page("c22", incoming("22"))
        assertTrue(ProviderMessageSync(port, fresh).run().added.isEmpty())
        port.pages += page("c23", incoming("23"))
        assertEquals(listOf("23"), ProviderMessageSync(port, fresh).run().added.map { it.providerId })
        assertEquals(23, fresh.messages.size)
    }

    @Test
    fun `a failed picture stays missing and the next try gets it`() {
        port.pages += page("c1", incoming("1", "m1"))
        port.mediaBytes = null
        sync.run()
        assertNull(store.media.getValue("m1"))
        port.mediaBytes = byteArrayOf(7)
        assertEquals(0, sync.fetchMedia())
        assertEquals(7.toByte(), store.media.getValue("m1")!![0])
    }

    @Test
    fun `a port that throws leaves the message not confirmed and the pass goes on`() {
        var requests = 0
        val broken = object : ProviderMessagePort {
            override fun fetch(cursor: String) = page("c1", incoming("1"))
            override fun media(ref: String): ByteArray? = null
            override fun send(message: ProviderOutgoing): ProviderSendOutcome {
                requests++
                throw IllegalStateException("broken")
            }
        }
        store.queue("r1")
        ProviderMessageSync(broken, store).run()
        ProviderMessageSync(broken, store).run()
        assertEquals(VoipMessageStatus.UNKNOWN, store.status("r1"))
        assertEquals(1, requests)
        assertEquals(setOf("1"), store.messages.keys)
    }

    @Test
    fun `no answer stays sending and is repeated with the same reference`() {
        store.queue("r1")
        port.outcome = ProviderSendOutcome.NoAnswer
        sync.run()
        assertEquals(VoipMessageStatus.SENDING, store.status("r1"))
        port.outcome = ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED)
        sync.run()
        sync.run()
        assertEquals(listOf("r1", "r1"), port.sent)
        assertEquals(VoipMessageStatus.SENT, store.status("r1"))
    }

    @Test
    fun `a port that cannot retry turns no answer into unknown once`() {
        val noRetry = object : FakePort() {
            override val retriesNoAnswer: Boolean get() = false
        }
        val store2 = FakeStore()
        val sync2 = ProviderMessageSync(noRetry, store2)
        store2.queue("r9")
        noRetry.outcome = ProviderSendOutcome.NoAnswer
        sync2.run()
        assertEquals(VoipMessageStatus.UNKNOWN, store2.status("r9"))
        assertEquals("", store2.errors["r9"])
        sync2.run()
        assertEquals(listOf("r9"), noRetry.sent) // never a second request with the same reference
    }

    @Test
    fun `a refused send records its fixed-category reason as rejected`() {
        store.queue("r1")
        port.outcome = ProviderSendOutcome.Answered(ProviderStatus.REFUSED, "fixed-category-reason")
        sync.run()
        assertEquals(VoipMessageStatus.REJECTED, store.status("r1"))
        assertEquals("fixed-category-reason", store.errors["r1"])
    }

    @Test
    fun `an accepted send keeps the empty reason`() {
        store.queue("r1")
        port.outcome = ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED, "")
        sync.run()
        assertEquals(VoipMessageStatus.SENT, store.status("r1"))
        assertEquals("", store.errors["r1"])
    }

    @Test
    fun `a provider-network refusal records an empty reason as rejected`() {
        store.queue("r1")
        port.outcome = ProviderSendOutcome.Answered(ProviderStatus.PENDING)
        port.pages += ProviderFetch.Page(emptyList(), listOf(ProviderStatusChange("r1", ProviderStatus.REFUSED)), "c1")
        sync.run()
        assertEquals(VoipMessageStatus.REJECTED, store.status("r1"))
        assertEquals("", store.errors["r1"])
    }

    @Test
    fun `statuses are honest`() {
        store.queue("r1")
        fun report(status: ProviderStatus): VoipMessageStatus? {
            port.pages += ProviderFetch.Page(emptyList(), listOf(ProviderStatusChange("r1", status)), "c")
            sync.run()
            return store.status("r1")
        }
        port.outcome = ProviderSendOutcome.Answered(ProviderStatus.PENDING)
        assertEquals(VoipMessageStatus.SENDING, report(ProviderStatus.PENDING))
        assertEquals(VoipMessageStatus.SENT, report(ProviderStatus.ACCEPTED))
        assertEquals(VoipMessageStatus.DELIVERED, report(ProviderStatus.DELIVERED))
        assertEquals(VoipMessageStatus.DELIVERED, report(ProviderStatus.ACCEPTED))
        port.pages += ProviderFetch.Page(emptyList(), listOf(ProviderStatusChange("other", ProviderStatus.REFUSED)), "c")
        sync.run()
        assertNull(store.status("other"))
    }

    @Test
    fun `a refused send shows Rejected and keeps the provider words verbatim`() {
        store.queue("r1")
        port.outcome = ProviderSendOutcome.Answered(ProviderStatus.REFUSED, "no_login")
        sync.run()
        assertEquals(VoipMessageStatus.REJECTED, store.status("r1"))
        assertEquals("no_login", store.details["r1"])
    }

    @Test
    fun `a refused fetch status shows Rejected without words`() {
        store.queue("r2")
        port.outcome = ProviderSendOutcome.NoAnswer
        port.pages += ProviderFetch.Page(emptyList(), listOf(ProviderStatusChange("r2", ProviderStatus.REFUSED)), "c")
        sync.run()
        assertEquals(VoipMessageStatus.REJECTED, store.status("r2"))
        assertEquals("", store.details["r2"])
    }

    @Test
    fun `a later wordless refusal never wipes stored provider words`() {
        store.queue("r3")
        port.outcome = ProviderSendOutcome.Answered(ProviderStatus.REFUSED, "SIP 486 Busy Here")
        sync.run()
        assertEquals("SIP 486 Busy Here", store.details["r3"])
        port.pages += ProviderFetch.Page(emptyList(), listOf(ProviderStatusChange("r3", ProviderStatus.REFUSED)), "c")
        sync.run()
        assertEquals(VoipMessageStatus.REJECTED, store.status("r3"))
        assertEquals("SIP 486 Busy Here", store.details["r3"])
    }

    @Test
    fun `a refused send with empty reason keeps Rejected and empty words`() {
        store.queue("r4")
        port.outcome = ProviderSendOutcome.Answered(ProviderStatus.REFUSED)
        sync.run()
        assertEquals(VoipMessageStatus.REJECTED, store.status("r4"))
        assertEquals("", store.details["r4"])
    }
    @Test
    fun `short texts stay on SIP, long texts and pictures use the provider`() {
        fun way(to: String, text: String, vararg media: Int, ready: Boolean = true) =
            ProviderSendPolicy.choose(to, text, media.toList(), ready)
        val phone = "+12265550100@toronto.example"
        assertEquals(ProviderSendPolicy.Way.SIP, way(phone, "a".repeat(160)))
        assertEquals(ProviderSendPolicy.Way.PROVIDER, way(phone, "a".repeat(161)))
        assertEquals(ProviderSendPolicy.Way.PROVIDER, way(phone, "é€".repeat(60)))
        assertEquals(ProviderSendPolicy.Way.SIP, way(phone, "ж".repeat(70)))
        assertEquals(ProviderSendPolicy.Way.PROVIDER, way(phone, "ж".repeat(71)))
        assertEquals(ProviderSendPolicy.Way.PROVIDER, way(phone, "", 900_000))
        assertEquals(ProviderSendPolicy.Way.TOO_LARGE, way(phone, "", 900_000, 400_000))
        assertEquals(ProviderSendPolicy.Way.TOO_LARGE, way(phone, "a".repeat(2049)))
        assertEquals(ProviderSendPolicy.Way.SIP, way("6012@pbx.local", "a".repeat(500)))
        assertEquals(ProviderSendPolicy.Way.SIP, way(phone, "a".repeat(500), ready = false))
        assertEquals(ProviderSendPolicy.Way.TOO_LARGE, way("6012@pbx.local", "", 10))
    }

    @Test
    fun `one contact is one thread however the number is written`() {
        val known = listOf("6012@pbx.local", "+12265550100@toronto.example")
        assertEquals(known[1], NanpNumber.sameContact("2265550100@toronto.example", known))
        assertEquals("2265550199@h", NanpNumber.sameContact("2265550199@h", known))
        assertEquals("6012@h", NanpNumber.sameContact("6012@h", known))
        assertNull(NanpNumber.digits("bob@h"))
        assertNull(NanpNumber.digits("+442071234567@h"))
        assertFalse(NanpNumber.digits("12265550100") == null)
    }

    // ── new chooseFor route tests ────────────────────────────────

    private val phone = "+12265550100@toronto.example"
    private val nonNanp = "6012@pbx.local"

    @Test
    fun `chooseFor non-NANP address no token no relay = SIP for plain text`() {
        val line = LineMessaging(token = false, relay = false)
        val line2 = LineMessaging(token = false, relay = false)
        assertEquals(ProviderSendPolicy.Way.SIP, ProviderSendPolicy.chooseFor(nonNanp, "hello", emptyList(), line))
        assertEquals(ProviderSendPolicy.Way.TOO_LARGE, ProviderSendPolicy.chooseFor(nonNanp, "hello", listOf(1000), line2))
    }

    @Test
    fun `chooseFor NANP with neither token nor relay = SIP for plain text`() {
        val line = LineMessaging(token = false, relay = false)
        assertEquals(ProviderSendPolicy.Way.SIP, ProviderSendPolicy.chooseFor(phone, "hello", emptyList(), line))
        assertEquals(ProviderSendPolicy.Way.TOO_LARGE, ProviderSendPolicy.chooseFor(phone, "hello", listOf(1000), line))
    }

    @Test
    fun `chooseFor picture with token = PROVIDER within limits`() {
        val line = LineMessaging(token = true, relay = false)
        val text = "a".repeat(326)
        assertEquals(ProviderSendPolicy.Way.PROVIDER, ProviderSendPolicy.chooseFor(phone, text, listOf(300_000), line))
    }

    @Test
    fun `chooseFor picture with token = TOO_LARGE when over 2048 bytes`() {
        val line = LineMessaging(token = true, relay = false)
        val text = "a".repeat(2049)
        assertEquals(ProviderSendPolicy.Way.TOO_LARGE, ProviderSendPolicy.chooseFor(phone, text, listOf(300_000), line))
    }

    @Test
    fun `chooseFor picture with token = TOO_LARGE when over MAX_MEDIA`() {
        val line = LineMessaging(token = true, relay = false)
        assertEquals(ProviderSendPolicy.Way.TOO_LARGE, ProviderSendPolicy.chooseFor(phone, "x", listOf(300_000, 300_000, 300_000, 100), line))
    }

    @Test
    fun `chooseFor picture with token = TOO_LARGE when over MAX_MEDIA_BYTES`() {
        val line = LineMessaging(token = true, relay = false)
        assertEquals(ProviderSendPolicy.Way.TOO_LARGE, ProviderSendPolicy.chooseFor(phone, "x", listOf(700_000, 600_000), line))
    }

    @Test
    fun `chooseFor relay text one SMS = SIP`() {
        val line = LineMessaging(token = true, relay = true)
        val text = "a".repeat(100)
        assertEquals(ProviderSendPolicy.Way.SIP, ProviderSendPolicy.chooseFor(phone, text, emptyList(), line, ProviderSendPolicy.DEFAULT_LONG_TEXT))
    }

    @Test
    fun `chooseFor relay text longer = PROVIDER`() {
        val line = LineMessaging(token = true, relay = true)
        val text = "a".repeat(200)  // > 1 SMS part, but < 2048 bytes
        assertEquals(ProviderSendPolicy.Way.PROVIDER, ProviderSendPolicy.chooseFor(phone, text, emptyList(), line, ProviderSendPolicy.DEFAULT_LONG_TEXT))
    }

    @Test
    fun `chooseFor relay text over 2048 = TOO_LARGE`() {
        val line = LineMessaging(token = true, relay = true)
        val text = "a".repeat(2049)
        assertEquals(ProviderSendPolicy.Way.TOO_LARGE, ProviderSendPolicy.chooseFor(phone, text, emptyList(), line, ProviderSendPolicy.DEFAULT_LONG_TEXT))
    }

    @Test
    fun `chooseFor token only short text = SIP (unchanged)`() {
        val line = LineMessaging(token = true, relay = false)
        val text = "a".repeat(100)  // <= 160 bytes and 1 part
        assertEquals(ProviderSendPolicy.Way.SIP, ProviderSendPolicy.chooseFor(phone, text, emptyList(), line, ProviderSendPolicy.DEFAULT_LONG_TEXT))
    }

    @Test
    fun `chooseFor token only long text default SIP_SPLIT is SIP always`() {
        val line = LineMessaging(token = true, relay = false)
        val text = "a".repeat(200)
        assertEquals(ProviderSendPolicy.Way.SIP, ProviderSendPolicy.chooseFor(phone, text, emptyList(), line))
    }

    @Test
    fun `chooseFor token only 200 chars longText TOKEN_ONE_MESSAGE is PROVIDER`() {
        val line = LineMessaging(token = true, relay = false)
        val text = "a".repeat(200)
        assertEquals(ProviderSendPolicy.Way.PROVIDER, ProviderSendPolicy.chooseFor(phone, text, emptyList(), line, ProviderSendPolicy.LongTextRoute.TOKEN_ONE_MESSAGE))
    }

    @Test
    fun `chooseFor token only 2049 bytes TOKEN_ONE_MESSAGE = TOO_LARGE`() {
        val line = LineMessaging(token = true, relay = false)
        val text = "a".repeat(2049)
        assertEquals(ProviderSendPolicy.Way.TOO_LARGE, ProviderSendPolicy.chooseFor(phone, text, emptyList(), line, ProviderSendPolicy.LongTextRoute.TOKEN_ONE_MESSAGE))
    }

    @Test
    fun `chooseFor token only 2049 bytes SIP_SPLIT = SIP (never TOO_LARGE here)`() {
        val line = LineMessaging(token = true, relay = false)
        val text = "a".repeat(2049)
        assertEquals(ProviderSendPolicy.Way.SIP, ProviderSendPolicy.chooseFor(phone, text, emptyList(), line, ProviderSendPolicy.LongTextRoute.SIP_SPLIT))
    }

    @Test
    fun `a source that only receives leaves the open sends of the line alone`() {
        val mailbox = object : FakePort() { override val canSend get() = false }
        mailbox.outcome = ProviderSendOutcome.Answered(ProviderStatus.REFUSED)
        store.queue("r1")
        ProviderMessageSync(mailbox, store).run()
        assertEquals(VoipMessageStatus.SENDING, store.statuses["r1"])
        assertTrue(mailbox.sent.isEmpty())
        sync.run()
        assertEquals(VoipMessageStatus.SENT, store.statuses["r1"])
    }

    @Test
    fun `a relay and a mailbox read one after the other store each text once`() {
        val mailbox = FakePort()
        val mailboxStore = object : ProviderMessageStore by store {
            private var own = ""
            override fun cursor() = own
            override fun saveCursor(cursor: String) { own = cursor }
        }
        port.pages += page("r1", incoming("7"))
        mailbox.pages += page("n1", incoming("mailbox:7"), incoming("mailbox:8"))
        assertEquals(listOf("7"), sync.run().added.map { it.providerId })
        assertEquals(listOf("mailbox:8"), ProviderMessageSync(mailbox, mailboxStore).run().added.map { it.providerId })
        assertEquals("r1", store.cursor())
        assertEquals("n1", mailboxStore.cursor())
    }

    @Test
    fun `a passed over text for another number reaches the store`() {
        port.pages += page("c1")
        sync.run()
        assertEquals(0, store.otherNumbers)
        port.pages += ProviderFetch.Page(emptyList(), emptyList(), "c2", otherNumber = true)
        sync.run()
        assertEquals(1, store.otherNumbers)
    }

    @Test
    fun `a refusal without words keeps the stored words, a resend clears them`() {
        val rejected = VoipMessageStatus.REJECTED
        assertEquals("undelivered", detailToStore(rejected, "", "undelivered"))
        assertEquals("limit_reached", detailToStore(rejected, "limit_reached", "undelivered"))
        assertEquals("", detailToStore(VoipMessageStatus.SENDING, "", "undelivered"))
        assertEquals("", detailToStore(VoipMessageStatus.DELIVERED, "", "undelivered"))
        assertEquals("", detailToStore(rejected, "", ProviderSendAttempts.SEND_ERROR)) // ours, not the provider's
        assertEquals("", detailToStore(rejected, "", ProviderSendAttempts.RELAY_REFUSED)) // ours, not the provider's
        assertEquals("", detailToStore(rejected, "", ProviderSendAttempts.RELAY_AUTH_REFUSED)) // ours, not the provider's
        assertEquals("", detailToStore(rejected, "", ProviderSendAttempts.PICTURE_NOT_READY)) // ours, not the provider's
    }
}
