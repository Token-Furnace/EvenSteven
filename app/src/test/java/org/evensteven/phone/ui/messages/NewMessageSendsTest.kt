package org.evensteven.phone.ui.messages

import org.evensteven.phone.messaging.VoipMessageSendResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #820: the outcome of a new message reaches the dialog that is on screen now. */
class NewMessageSendsTest {
    private val sends = NewMessageSends()
    private val payload = NewMessageSendPayload("carrier:1", "600", "hi")
    private val sent = VoipMessageSendResult.Dispatched("1", "thread")
    private val first = mutableListOf<VoipMessageSendResult>()
    private val second = mutableListOf<VoipMessageSendResult>()

    private fun into(list: MutableList<VoipMessageSendResult>) =
        { p: NewMessageSendPayload, r: VoipMessageSendResult -> assertEquals(payload, p); list.add(r) }

    @Test
    fun recreatedDialogGetsTheOutcome() {
        val token = sends.begin(payload, into(first))
        sends.detach(token)
        assertTrue(sends.attach(token, into(second)))
        assertTrue(sends.settle(token, sent))
        assertEquals(emptyList<VoipMessageSendResult>(), first)
        assertEquals(listOf(sent), second)
    }

    @Test
    fun outcomeBetweenTwoDialogsIsKeptAndReported() {
        val token = sends.begin(payload, into(first))
        sends.detach(token)
        assertFalse(sends.settle(token, sent))
        assertTrue(sends.attach(token, into(second)))
        assertEquals(listOf(sent), second)
    }

    /** Home during the send: the stopped dialog gets the outcome, then comes back from older saved state. */
    @Test
    fun outcomeShownInAStoppedDialogReachesTheOneRestoredFromOlderState() {
        val token = sends.begin(payload, into(first))
        assertTrue(sends.settle(token, sent))
        sends.detach(token)
        assertTrue(sends.attach(token, into(second)))
        assertEquals(listOf(sent), first)
        assertEquals(listOf(sent), second)
        assertFalse(sends.settle(token, sent))
        assertEquals(listOf(sent), second)
    }

    @Test
    fun onlyOldOutcomesAreDroppedNeverASendOnItsWay() {
        val waiting = sends.begin(payload, into(first))
        val tokens = List(NewMessageSends.KEPT_OUTCOMES + 1) { sends.begin(payload, into(first)) }
        tokens.forEach { sends.settle(it, sent) }
        assertFalse(sends.attach(tokens.first(), into(second)))
        assertTrue(sends.attach(tokens.last(), into(second)))
        assertEquals(1, second.size)
        assertTrue(sends.attach(waiting, into(second)))
        assertTrue(sends.settle(waiting, sent))
        assertEquals(2, second.size)
    }

    @Test
    fun closedDialogAndUnknownSendAreNotShown() {
        val token = sends.begin(payload, into(first))
        sends.forget(token)
        assertFalse(sends.settle(token, sent))
        assertFalse(sends.attach(token, into(second)))
        assertEquals(emptyList<VoipMessageSendResult>(), first + second)
    }

    /** #1152 round4: a dialog dismissed mid-send still clears its cache on settle. */
    @Test
    fun forgottenSendStillFiresItsScopedHookOnceOnSettle() {
        val token = sends.begin(payload, into(first))
        val fired = mutableListOf<String>()
        sends.onTokenSettle(token) { fired.add("cache") }
        sends.forget(token)
        assertFalse(sends.settle(token, sent))
        assertEquals(listOf("cache"), fired)
        sends.settle(token, sent)
        assertEquals(listOf("cache"), fired)
    }

    @Test
    fun detachedSendCountsOutstandingUntilItSettles() {
        val token = sends.begin(payload, into(first))
        sends.detach(token)
        assertTrue(sends.isOutstanding(token))
        assertTrue(sends.hasOutstandingSend())
        assertFalse(sends.settle(token, sent))
        assertFalse(sends.isOutstanding(token))
        assertFalse(sends.hasOutstandingSend())
    }

    @Test
    fun perTokenSettleHooksAreIsolatedAndFireOnce() {
        val a = sends.begin(payload, into(first))
        val b = sends.begin(payload, into(first))
        val firedA = mutableListOf<String>()
        val firedB = mutableListOf<String>()
        sends.onTokenSettle(a) { firedA.add("a") }
        sends.onTokenSettle(b) { firedB.add("b") }
        sends.settle(b, sent)
        assertEquals(emptyList<String>(), firedA)
        assertEquals(listOf("b"), firedB)
        sends.settle(a, sent)
        assertEquals(listOf("a"), firedA)
        assertEquals(listOf("b"), firedB)
        sends.settle(a, sent)
        assertEquals(listOf("a"), firedA)
    }

}
