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
        val outbox = mutableMapOf<String, ProviderOutgoing>()
        val media = mutableMapOf<String, ByteArray?>()

        override fun cursor() = saved
        override fun saveCursor(cursor: String) { saved = cursor }
        private var history = saved.isNotEmpty()
        override fun historyDone() = history
        override fun markHistoryDone() { history = true }
        override fun addIncoming(message: ProviderIncoming, firstSync: Boolean): Boolean {
            if (message.providerId in messages) return false
            messages[message.providerId] = message
            message.media.forEach { media[it.ref] = null }
            return true
        }
        override fun status(clientRef: String) = statuses[clientRef]
        override fun setStatus(clientRef: String, status: VoipMessageStatus, errorDetail: String) { statuses[clientRef] = status; details[clientRef] = errorDetail }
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

    private fun incoming(id: String, vararg media: String) =
        ProviderIncoming(id, "2265550100", 1L, "text $id", media.map { ProviderMediaRef(it, "image/png") })

    private fun page(cursor: String, vararg messages: ProviderIncoming, more: Boolean = false) =
        ProviderFetch.Page(messages.toList(), emptyList(), cursor, more)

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
        sync2.run()
        assertEquals(listOf("r9"), noRetry.sent) // never a second request with the same reference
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
}
