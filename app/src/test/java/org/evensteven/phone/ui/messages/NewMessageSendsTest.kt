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
        assertFalse(sends.attach(token, into(second)))
    }

    @Test
    fun closedDialogAndUnknownSendAreNotShown() {
        val token = sends.begin(payload, into(first))
        sends.forget(token)
        assertFalse(sends.settle(token, sent))
        assertFalse(sends.attach(token, into(second)))
        assertEquals(emptyList<VoipMessageSendResult>(), first + second)
    }
}
