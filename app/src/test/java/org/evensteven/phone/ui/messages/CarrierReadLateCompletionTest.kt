package org.evensteven.phone.ui.messages

import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * #1514 late completion after the time limit: the read keeps running past
 * "Loading took too long" and its late result still replaces the card
 * (#1509 comment 8133305474: keep the read running; if it finishes, show the
 * list), while a retry supersedes the old generation and role/consent lost
 * controls never surface stale rows. Offline fakes only: deterministic
 * delays, no device, no emulator.
 */
class CarrierReadLateCompletionTest {

    private fun thread(key: String = "t1") = VoipConversation(
        threadKey = key,
        accountId = "carrier",
        remoteAddress = "+15550000001",
        remoteDisplayName = "Peer",
        lastMessagePreview = "hi $key",
        lastTimestampMs = 1_700_000_000_000L,
        unreadCount = 0,
        transport = VoipMessageTransport.CARRIER_SMS,
    )

    private fun blocked(id: String = "b1") = VoipMessage(
        id = id,
        threadKey = "carrier:blocked",
        accountId = "carrier",
        remoteAddress = "+15550000002",
        remoteDisplayName = "Blocked",
        body = "spam",
        direction = VoipMessageDirection.INCOMING,
        status = VoipMessageStatus.RECEIVED,
        transport = VoipMessageTransport.CARRIER_SMS,
        timestampMs = 1_700_000_000_000L,
    )

    private class FakeReads {
        var quickDelayMs = 0L
        var fullDelayMs = 0L
        var quickRows: List<VoipConversation> = emptyList()
        var fullRows: Pair<List<VoipConversation>, List<VoipMessage>> = emptyList<VoipConversation>() to emptyList()
        var fullError: Throwable? = null
        var holderAvailable = true
        var roleLost = false
        var consentLost = false
        var quickCalls = 0
        var fullCalls = 0

        suspend fun quick(): List<VoipConversation> {
            delay(quickDelayMs)
            quickCalls++
            return if (roleLost || consentLost) emptyList() else quickRows
        }

        suspend fun full(): Pair<List<VoipConversation>, List<VoipMessage>> {
            delay(fullDelayMs)
            fullCalls++
            fullError?.let { throw it }
            return if (roleLost || consentLost) {
                emptyList<VoipConversation>() to emptyList()
            } else {
                fullRows
            }
        }
    }

    private class ReadState {
        var timedOut = false
        var loading = false
        var failed: CarrierReadFailure? = null
        var conversations: List<VoipConversation> = emptyList()
        var blocked: List<VoipMessage> = emptyList()
        var succeededEmpty = false
        var quickRowsPublished: List<VoipConversation>? = null
    }

    private fun attempt(
        state: ReadState,
        reads: FakeReads,
        gen: Int,
        currentGen: () -> Int = { gen },
        accessOff: Boolean = false,
        timeLimitMs: Long = 60,
    ): CarrierReadAttemptDecision = runBlocking {
        state.loading = true
        val decision = runCarrierReadAttempt(
            gen = gen,
            currentGen = currentGen,
            timedOutNow = { state.timedOut },
            loadingNow = { state.loading },
            applyTimeout = { timedOut, loading, failed ->
                state.timedOut = timedOut
                state.loading = loading
                if (failed != null) state.failed = failed
            },
            quickRead = { reads.quick() },
            onQuickRows = { state.quickRowsPublished = it },
            fullRead = { reads.full() },
            holderAvailable = { reads.holderAvailable },
            accessOff = accessOff,
            timeLimitMs = timeLimitMs,
        )
        applyCarrierReadDecision(
            decision,
            setConversations = { state.conversations = it },
            setBlocked = { state.blocked = it },
            setSucceededEmpty = { state.succeededEmpty = it },
            setFailed = { state.failed = it },
        )
        decision
    }

    // ── late completion after the time limit ───────────────────────────────

    @Test
    fun lateFullSuccessAfterTimeLimitReplacesTooLongWithTheList() {
        val state = ReadState()
        val reads = FakeReads().apply {
            quickRows = listOf(thread("quick"))
            fullRows = listOf(thread("late")) to listOf(blocked())
            fullDelayMs = 150
        }
        val decision = attempt(state, reads, gen = 1, timeLimitMs = 60)
        assertTrue("late success must land", decision is CarrierReadAttemptDecision.Full)
        assertEquals(listOf(thread("late")), state.conversations)
        assertEquals(listOf(blocked()), state.blocked)
        assertNull("the time-limit card must clear", state.failed)
        assertEquals(listOf(thread("quick")), state.quickRowsPublished)
        assertTrue(state.timedOut)
    }

    @Test
    fun lateEmptySuccessAfterTimeLimitShowsGenuineEmpty() {
        val state = ReadState()
        val reads = FakeReads().apply { fullDelayMs = 150 }
        val decision = attempt(state, reads, gen = 1, timeLimitMs = 60)
        assertTrue(decision is CarrierReadAttemptDecision.Full)
        val full = decision as CarrierReadAttemptDecision.Full
        assertTrue(full.conversations.isEmpty())
        assertTrue(full.succeededEmpty)
        assertNull(state.failed)
        assertTrue(state.succeededEmpty)
    }

    @Test
    fun lateQuickSuccessStillRendersThreadListFirstRows() {
        val state = ReadState()
        val reads = FakeReads().apply {
            quickDelayMs = 120
            quickRows = listOf(thread("late-quick"))
            fullDelayMs = 200
            fullRows = listOf(thread("full")) to emptyList()
        }
        val decision = attempt(state, reads, gen = 1, timeLimitMs = 60)
        assertTrue(decision is CarrierReadAttemptDecision.Full)
        assertEquals(listOf(thread("late-quick")), state.quickRowsPublished)
        assertEquals(listOf(thread("full")), state.conversations)
    }

    @Test
    fun lateFailureAfterTimeLimitKeepsTheTooLongCard() {
        val state = ReadState()
        val reads = FakeReads().apply {
            fullDelayMs = 150
            fullError = RuntimeException("provider down")
        }
        val decision = attempt(state, reads, gen = 1, timeLimitMs = 60)
        assertTrue("late failure must stay behind the time limit", decision is CarrierReadAttemptDecision.Discarded)
        assertEquals(CarrierReadFailure.TimeLimit, state.failed)
        assertTrue(state.conversations.isEmpty())
    }

    @Test
    fun lateAccessOffSuccessNeverShowsStateTwo() {
        val state = ReadState()
        val reads = FakeReads().apply {
            fullRows = listOf(thread("rows")) to emptyList()
            fullDelayMs = 150
        }
        val decision = attempt(state, reads, gen = 1, accessOff = true, timeLimitMs = 60)
        assertTrue(decision is CarrierReadAttemptDecision.AccessOff)
        assertEquals(CarrierReadFailure.AccessOff, state.failed)
        assertFalse(state.succeededEmpty)
    }

    // ── retry supersedes the old generation ────────────────────────────────

    @Test
    fun retryBeforeTheQuickReadSupersedesLateQuickRows() {
        val state = ReadState()
        val reads = FakeReads().apply {
            quickDelayMs = 100
            quickRows = listOf(thread("stale-quick"))
            fullDelayMs = 250
        }
        var current = 1
        var captured: CarrierReadAttemptDecision? = null
        runBlocking {
            state.loading = true
            val job = launch {
                captured = runCarrierReadAttempt(
                    gen = 1,
                    currentGen = { current },
                    timedOutNow = { state.timedOut },
                    loadingNow = { state.loading },
                    applyTimeout = { t, l, f ->
                        state.timedOut = t
                        state.loading = l
                        if (f != null) state.failed = f
                    },
                    quickRead = { reads.quick() },
                    onQuickRows = { state.quickRowsPublished = it },
                    fullRead = { reads.full() },
                    holderAvailable = { reads.holderAvailable },
                    accessOff = false,
                    timeLimitMs = 60,
                )
            }
            delay(50)
            current = 2 // the retry stamps its own generation
            job.join()
        }
        assertTrue(captured is CarrierReadAttemptDecision.Discarded)
        assertNull("stale quick rows must not land", state.quickRowsPublished)
    }

    @Test
    fun retryAfterTheQuickReadSupersedesTheLateFullList() {
        val state = ReadState()
        val reads = FakeReads().apply {
            quickRows = listOf(thread("quick-ok"))
            fullRows = listOf(thread("stale-full")) to emptyList()
            fullDelayMs = 20
        }
        var current = 1
        var captured: CarrierReadAttemptDecision? = null
        runBlocking {
            state.loading = true
            val job = launch {
                captured = runCarrierReadAttempt(
                    gen = 1,
                    currentGen = { current },
                    timedOutNow = { state.timedOut },
                    loadingNow = { state.loading },
                    applyTimeout = { t, l, f ->
                        state.timedOut = t
                        state.loading = l
                        if (f != null) state.failed = f
                    },
                    quickRead = { reads.quick() },
                    onQuickRows = { state.quickRowsPublished = it },
                    fullRead = {
                        // The retry arrives while this full read is in flight. Stamped here,
                        // not after a fixed delay: on a busy machine the quick read could
                        // start later than the delay and its rows were then rightly dropped.
                        current = 2
                        reads.full()
                    },
                    holderAvailable = { reads.holderAvailable },
                    accessOff = false,
                    timeLimitMs = 60,
                )
            }
            job.join()
        }
        assertTrue(captured is CarrierReadAttemptDecision.Discarded)
        assertEquals(listOf(thread("quick-ok")), state.quickRowsPublished)
        assertTrue(state.conversations.isEmpty())
    }

    // ── role / consent lost controls ───────────────────────────────────────

    @Test
    fun roleLostMidReadDiscardsRowsAndClearsTheCard() {
        val state = ReadState()
        val reads = FakeReads().apply {
            quickRows = listOf(thread("stale"))
            fullRows = listOf(thread("stale-full")) to listOf(blocked("stale-blocked"))
            fullDelayMs = 150
            roleLost = true
        }
        val decision = attempt(state, reads, gen = 1, timeLimitMs = 60)
        assertTrue(decision is CarrierReadAttemptDecision.Full)
        val full = decision as CarrierReadAttemptDecision.Full
        assertTrue("lost role must discard rows", full.conversations.isEmpty())
        assertTrue(full.blocked.isEmpty())
        assertNull(state.failed)
    }

    @Test
    fun consentLostMidReadDiscardsRowsToo() {
        val state = ReadState()
        val reads = FakeReads().apply {
            fullRows = listOf(thread("stale")) to emptyList()
            fullDelayMs = 150
            consentLost = true
        }
        val decision = attempt(state, reads, gen = 1, timeLimitMs = 60)
        assertTrue(decision is CarrierReadAttemptDecision.Full)
        val full = decision as CarrierReadAttemptDecision.Full
        assertTrue(full.conversations.isEmpty())
        assertEquals(emptyList<VoipConversation>(), state.conversations)
    }

    // ── unchanged fast paths ───────────────────────────────────────────────

    @Test
    fun fastSuccessBeforeTheLimitPublishesAsBefore() {
        val state = ReadState()
        val reads = FakeReads().apply {
            fullRows = listOf(thread("fast")) to listOf(blocked("fast-blocked"))
        }
        val decision = attempt(state, reads, gen = 1, timeLimitMs = 60)
        assertTrue(decision is CarrierReadAttemptDecision.Full)
        assertEquals(listOf(thread("fast")), state.conversations)
        assertEquals(listOf(blocked("fast-blocked")), state.blocked)
        assertFalse(state.timedOut)
        assertNull(state.failed)
    }

    @Test
    fun fastFailureBeforeTheLimitReportsTheFailure() {
        val state = ReadState()
        val reads = FakeReads().apply { fullError = RuntimeException("carrier_sms_null_cursor") }
        val decision = attempt(state, reads, gen = 1, timeLimitMs = 60)
        assertTrue(decision is CarrierReadAttemptDecision.Failed)
        assertEquals(CarrierReadFailure.NoReason, (decision as CarrierReadAttemptDecision.Failed).failure)
        assertEquals(CarrierReadFailure.NoReason, state.failed)
        assertFalse(state.succeededEmpty)
    }

    @Test
    fun unavailableHolderDiscardsTheFullReadButKeepsQuickRows() {
        val state = ReadState()
        val reads = FakeReads().apply {
            quickRows = listOf(thread("quick-only"))
            holderAvailable = false
        }
        val decision = attempt(state, reads, gen = 1, timeLimitMs = 60)
        assertTrue(decision is CarrierReadAttemptDecision.Discarded)
        assertEquals(listOf(thread("quick-only")), state.quickRowsPublished)
    }
}
