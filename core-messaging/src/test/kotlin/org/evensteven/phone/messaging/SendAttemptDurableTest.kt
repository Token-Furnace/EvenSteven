package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessageStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SendAttemptDurableTest {

    /** Not an Exception: a port that throws is caught and settled, a dying process runs no more code. */
    private class ProcessDeath : Error("process death")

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
            if (throwOnSend) throw ProcessDeath()
            return outcome
        }
    }

    private class DurableLog : SendAttemptLog {
        // clientRef -> the marked route repeats safely with the same reference
        private val marks = mutableMapOf<String, Boolean>()
        override fun started(clientRef: String): Boolean = clientRef in marks
        override fun startedOnRetrySafeRoute(clientRef: String): Boolean = marks[clientRef] == true
        override fun markStarted(clientRef: String) { marks[clientRef] = false }
        override fun markStarted(clientRef: String, retriesNoAnswer: Boolean) { marks[clientRef] = retriesNoAnswer }
        override fun finished(clientRef: String) { marks -= clientRef }
    }

    private class FakeStore(private var saved: String = "c0") : ProviderMessageStore {
        override fun announce(message: ProviderIncoming) = Unit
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
        } catch (_: ProcessDeath) {
        }
        assertEquals(VoipMessageStatus.SENDING, store.status("r1"))
        assertTrue(log.started("r1"))

        val port2 = CountingPort(log).apply { outcome = ProviderSendOutcome.NoAnswer }
        ProviderMessageSync(port2, store, log).run()
        assertEquals(1, port.sent.size + port2.sent.size)
        assertEquals(VoipMessageStatus.UNKNOWN, store.status("r1"))
    }

    @Test
    fun `our own broken send never undoes an acceptance the carrier already gave`() {
        val log = DurableLog()
        val store = FakeStore()
        val port = object : CountingPort(log) {
            override fun send(message: ProviderOutgoing): ProviderSendOutcome {
                store.statuses[message.clientRef] = VoipMessageStatus.SENT
                throw IllegalStateException("broken")
            }
        }
        store.queue("r1")
        ProviderMessageSync(port, store, log).run()
        assertEquals(VoipMessageStatus.SENT, store.status("r1"))
    }

    @Test
    fun `a port that throws is not confirmed at once, keeps no mark and is not asked again`() {
        val log = DurableLog()
        val port = object : CountingPort(log) {
            override fun send(message: ProviderOutgoing): ProviderSendOutcome {
                super.send(message)
                throw IllegalStateException("broken")
            }
        }
        val store = FakeStore()
        store.queue("r1")
        ProviderMessageSync(port, store, log).run()
        assertTrue(port.markPresentOnSend)
        assertEquals(VoipMessageStatus.UNKNOWN, store.status("r1"))
        assertFalse(log.started("r1"))
        ProviderMessageSync(port, store, log).run()
        assertEquals(listOf("r1"), port.sent)
    }

    @Test
    fun `a mark that cannot be stored is a definite failure, nothing left`() {
        val broken = object : SendAttemptLog {
            override fun started(clientRef: String) = false
            override fun markStarted(clientRef: String) = throw IllegalStateException("disk full")
            override fun finished(clientRef: String) = Unit
        }
        val port = CountingPort()
        val store = FakeStore()
        store.queue("r1")
        val attempts = ProviderSendAttempts(store::status, store::setStatus)
        attempts.run("r1") { handOver ->
            ProviderMessageSync(port, store, broken).deliver(store.outbox.getValue("r1"), handOver)
        }
        assertEquals(emptyList<String>(), port.sent)
        assertEquals(VoipMessageStatus.FAILED, store.status("r1"))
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
    fun `an answered attempt leaves no mark so a later resend goes out`() {
        val log = DurableLog()
        val port = CountingPort(log).apply { outcome = ProviderSendOutcome.Answered(ProviderStatus.REFUSED) }
        val store = FakeStore()
        store.queue("r1")
        ProviderMessageSync(port, store, log).run()
        assertEquals(VoipMessageStatus.REJECTED, store.status("r1"))
        assertFalse(log.started("r1"))

        store.statuses["r1"] = VoipMessageStatus.SENDING // what a tap on "retry" does
        port.outcome = ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED)
        ProviderMessageSync(port, store, log).run()
        assertEquals(listOf("r1", "r1"), port.sent)
        assertEquals(VoipMessageStatus.SENT, store.status("r1"))
    }

    @Test
    fun `an interrupted direct attempt is not repeated through a relay the line got later`() {
        val log = DurableLog()
        val direct = CountingPort(log).apply { throwOnSend = true }
        val store = FakeStore()
        store.queue("r1")
        runCatching { ProviderMessageSync(direct, store, log).run() }
        val relay = object : CountingPort(log) {
            override val retriesNoAnswer: Boolean get() = true
        }
        ProviderMessageSync(relay, store, log).run()
        assertEquals(emptyList<String>(), relay.sent)
        assertEquals(VoipMessageStatus.UNKNOWN, store.status("r1"))
    }

    @Test
    fun `relay type port still repeats with the same clientRef`() {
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

    // #948: a relay attempt with no answer leaves a durable mark. When the
    // line then gets a token, the attempt may already have left by the old
    // route: it becomes UNKNOWN and no request goes out by itself.
    @Test
    fun `relay attempt unanswered then token added is not confirmed and never sent direct`() {
        val log = DurableLog()
        val relay = object : CountingPort(log) {
            override val retriesNoAnswer: Boolean get() = true
        }.apply { outcome = ProviderSendOutcome.NoAnswer }
        val store = FakeStore()
        store.queue("r1")
        ProviderMessageSync(relay, store, log).run()
        assertEquals(listOf("r1"), relay.sent)
        assertEquals(VoipMessageStatus.SENDING, store.status("r1"))
        assertTrue("the relay attempt must leave a durable mark", log.started("r1"))
        assertTrue(log.startedOnRetrySafeRoute("r1"))

        val direct = CountingPort(log).apply {
            outcome = ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED)
        }
        ProviderMessageSync(direct, store, log).run()
        assertEquals("zero direct requests", emptyList<String>(), direct.sent)
        assertEquals(VoipMessageStatus.UNKNOWN, store.status("r1"))
        assertFalse(log.started("r1"))
    }

    @Test
    fun `relay-only line keeps its safe retry after an unanswered attempt`() {
        val log = DurableLog()
        val relay = object : CountingPort(log) {
            override val retriesNoAnswer: Boolean get() = true
        }.apply { outcome = ProviderSendOutcome.NoAnswer }
        val store = FakeStore()
        store.queue("r1")
        ProviderMessageSync(relay, store, log).run()
        assertEquals(VoipMessageStatus.SENDING, store.status("r1"))

        relay.outcome = ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED)
        ProviderMessageSync(relay, store, log).run()
        assertEquals(listOf("r1", "r1"), relay.sent)
        assertEquals(VoipMessageStatus.SENT, store.status("r1"))
        assertFalse(log.started("r1"))
    }
}
