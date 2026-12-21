package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessageStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SendAttemptDurableTest {

    private open class CountingPort(
        private val log: SendAttemptLog? = null,
    ) : ProviderMessagePort {
        val sent = mutableListOf<String>()
        var outcome: ProviderSendOutcome = ProviderSendOutcome.NoAnswer
        var throwOnSend: Boolean = false
        var markPresentOnSend: Boolean = false
        override val retriesNoAnswer: Boolean get() = false
        override fun fetch(cursor: String): ProviderFetch =
            ProviderFetch.Page(emptyList(), emptyList(), cursor)
        override fun media(ref: String): ByteArray? = null
        override fun send(message: ProviderOutgoing): ProviderSendOutcome {
            sent += message.clientRef
            markPresentOnSend = log?.started(message.clientRef) == true
            if (throwOnSend) throw RuntimeException("process death")
            return outcome
        }
    }

    private class DurableLog : SendAttemptLog {
        private val marks = mutableSetOf<String>()
        override fun started(clientRef: String): Boolean = clientRef in marks
        override fun markStarted(clientRef: String) { marks += clientRef }
        override fun finished(clientRef: String) { marks -= clientRef }
    }

    private class FakeStore(private var saved: String = "c0") : ProviderMessageStore {
        val statuses = mutableMapOf<String, VoipMessageStatus>()
        val outbox = mutableMapOf<String, ProviderOutgoing>()
        override fun cursor() = saved
        override fun saveCursor(cursor: String) { saved = cursor }
        private var history = saved.isNotEmpty()
        override fun historyDone() = history
        override fun markHistoryDone() { history = true }
        override fun addIncoming(message: ProviderIncoming, firstSync: Boolean): Boolean = true
        override fun status(clientRef: String) = statuses[clientRef]
        override fun setStatus(clientRef: String, status: VoipMessageStatus, errorDetail: String) { statuses[clientRef] = status }
        override fun unanswered() = outbox.values.filter { statuses[it.clientRef] == VoipMessageStatus.SENDING }
        override fun missingMedia() = emptyList<ProviderMediaRef>()
        override fun saveMedia(ref: String, bytes: ByteArray) = Unit
        fun queue(ref: String) {
            outbox[ref] = ProviderOutgoing(ref, "2265550100", "hello", emptyList())
            statuses[ref] = VoipMessageStatus.SENDING
        }
    }

    @Test
    fun `mark is written before the request leaves`() {
        val log = DurableLog()
        val port = CountingPort(log).apply { outcome = ProviderSendOutcome.NoAnswer }
        val store = FakeStore()
        store.queue("r1")
        ProviderMessageSync(port, store, log).run()
        assertTrue(port.markPresentOnSend)
        assertEquals(1, port.sent.size)
    }

    @Test
    fun `process death after the request leaves keeps one request`() {
        val log = DurableLog()
        val port = CountingPort(log).apply { throwOnSend = true }
        val store = FakeStore()
        store.queue("r1")
        try {
            ProviderMessageSync(port, store, log).run()
        } catch (_: RuntimeException) {
        }
        assertEquals(VoipMessageStatus.SENDING, store.status("r1"))
        assertTrue(log.started("r1"))

        val port2 = CountingPort(log).apply { outcome = ProviderSendOutcome.NoAnswer }
        ProviderMessageSync(port2, store, log).run()
        assertEquals(1, port.sent.size + port2.sent.size)
        assertEquals(VoipMessageStatus.UNKNOWN, store.status("r1"))
    }

    @Test
    fun `process death before the mark sends once after restart`() {
        val log = DurableLog() // no mark present
        val port = CountingPort(log).apply { outcome = ProviderSendOutcome.NoAnswer }
        val store = FakeStore()
        store.queue("r1")
        ProviderMessageSync(port, store, log).run()
        assertEquals(1, port.sent.size)
        assertEquals(VoipMessageStatus.UNKNOWN, store.status("r1"))
    }

    @Test
    fun `process death after the mark before the request is not sent again`() {
        val log = DurableLog()
        log.markStarted("r1")
        val port = CountingPort(log)
        val store = FakeStore()
        store.queue("r1")
        ProviderMessageSync(port, store, log).run()
        assertEquals(0, port.sent.size)
        assertEquals(VoipMessageStatus.UNKNOWN, store.status("r1"))
    }

    @Test
    fun `user resend after unknown or refused sends exactly once`() {
        val log = DurableLog()
        val port = CountingPort(log).apply { outcome = ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED) }
        val store = FakeStore()
        store.queue("r1")

        // unknown case
        store.statuses["r1"] = VoipMessageStatus.UNKNOWN
        store.statuses["r1"] = VoipMessageStatus.SENDING
        ProviderMessageSync(port, store, log).deliver(ProviderOutgoing("r1", "2265550100", "hello", emptyList()))
        assertEquals(1, port.sent.size)

        // refused case (REFUSED -> FAILED in the store)
        val port2 = CountingPort(log).apply { outcome = ProviderSendOutcome.Answered(ProviderStatus.REFUSED) }
        val store2 = FakeStore()
        store2.queue("r2")
        store2.statuses["r2"] = VoipMessageStatus.FAILED
        store2.statuses["r2"] = VoipMessageStatus.SENDING
        ProviderMessageSync(port2, store2, log).deliver(ProviderOutgoing("r2", "2265550100", "hello", emptyList()))
        assertEquals(1, port2.sent.size)
    }

    @Test
    fun `relay type port still repeats with the same clientRef`() {
        val noRetryFalsePort = object : CountingPort() {
            override val retriesNoAnswer: Boolean get() = true
        }
        // Use a real FakePort-style repeating port instead.
        val port = object : ProviderMessagePort {
            val sent = mutableListOf<String>()
            var outcome: ProviderSendOutcome = ProviderSendOutcome.NoAnswer
            override fun fetch(cursor: String): ProviderFetch = ProviderFetch.Page(emptyList(), emptyList(), cursor)
            override fun media(ref: String): ByteArray? = null
            override fun send(message: ProviderOutgoing): ProviderSendOutcome {
                sent += message.clientRef
                return outcome
            }
            override val retriesNoAnswer: Boolean get() = true
        }
        val store = FakeStore()
        store.queue("r3")
        val sync = ProviderMessageSync(port, store)
        port.outcome = ProviderSendOutcome.NoAnswer
        sync.run()
        assertEquals(VoipMessageStatus.SENDING, store.status("r3"))
        port.outcome = ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED)
        sync.run()
        sync.run()
        assertEquals(listOf("r3", "r3"), port.sent)
        assertEquals(VoipMessageStatus.SENT, store.status("r3"))
    }
}
