package org.evensteven.phone.sms

import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.phone.ui.messages.NewMessageUiEvent
import org.evensteven.phone.ui.messages.NewMessageUiState
import org.evensteven.phone.ui.messages.RegistrationKind
import org.evensteven.phone.ui.messages.ThreadUiEvent
import org.evensteven.phone.ui.messages.ThreadUiState
import org.evensteven.phone.ui.messages.reduceNewMessageUiState
import org.evensteven.phone.ui.messages.reduceThreadUiState
import org.evensteven.phone.ui.messages.toSendOutcome
import org.evensteven.smsprovider.OutgoingSmsPart
import org.evensteven.smsprovider.OutgoingSmsPartId
import org.evensteven.smsprovider.OutgoingSmsPartState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #803: the real outcome of a carrier send reaches the screen that sent it. */
class CarrierTextSendTest {
    private val results = mutableListOf<VoipMessageSendResult>()
    private val notices = mutableListOf<String>()

    private fun run(screenShown: Boolean = true, send: () -> VoipMessageSendResult) = sendCarrierText(
        background = { it() },
        main = { it() },
        failureText = { carrierFailureText(it, "Failed", "Not confirmed") },
        notify = { notices += it },
        onResult = { results += it; screenShown },
        send = send,
    )

    @Test
    fun `a retried text whose new row reuses the old id can be retried again`() {
        val claims = CarrierRetryClaims()
        val failedRows = mutableSetOf<Long>()
        // Like Android's sms table: the next id is the highest one present plus one.
        fun sendAndFail(): Long = ((failedRows.maxOrNull() ?: 0L) + 1).also { failedRows += it; claims.rowInserted(it) }
        fun retry(id: Long): Boolean = claims.take(id).also { if (it) failedRows -= id }

        val first = sendAndFail()
        assertTrue(retry(first))
        assertFalse("a double press sends once", retry(first))
        val second = sendAndFail()
        assertEquals(first, second)
        assertTrue("the second Retry must not silently do nothing", retry(second))
    }

    @Test
    fun `a lost SMS role is reported in plain words`() {
        // #1103: not the internal category echoed back ("sms role not held").
        assertEquals(
            "Failed (EvenSteven is not the SMS app)",
            carrierFailureText(VoipMessageSendResult.Failed("sms_role_not_held"), "Failed", "Not confirmed"),
        )
    }

    @Test
    fun `nothing is reported before the radio has answered`() {
        var work: (() -> Unit)? = null
        sendCarrierText({ work = it }, { it() }, { it.reason }, { notices += it }, { results += it; true }) {
            VoipMessageSendResult.Dispatched("id", "t")
        }
        assertTrue(results.isEmpty())
        work!!()
        assertEquals(listOf<VoipMessageSendResult>(VoipMessageSendResult.Dispatched("id", "t")), results)
    }

    @Test
    fun `a failure reaches its screen with the reason`() {
        run { VoipMessageSendResult.Failed("no_sms_manager") }
        assertEquals("Failed (no sms manager)", (results.single() as VoipMessageSendResult.Failed).reason)
        assertTrue(notices.isEmpty())
    }

    @Test
    fun `a failure after the screen is gone is still announced`() {
        run(screenShown = false) { VoipMessageSendResult.Failed("carrier_gate_refused") }
        assertEquals(listOf("Failed (carrier gate refused)"), notices)
    }

    @Test
    fun `an escaped exception is not confirmed`() {
        run { error("x") }
        val failed = results.single() as VoipMessageSendResult.Failed
        assertTrue(failed.mayHaveLeft)
        assertEquals("Not confirmed (error)", failed.reason)
    }

    @Test
    fun `an exception is a definite failure only before the hand-over`() {
        assertFalse((carrierSendOutcome { error("x") } as VoipMessageSendResult.Failed).mayHaveLeft)
        val after = carrierSendOutcome { handOver -> handOver(); error("x") }
        assertTrue((after as VoipMessageSendResult.Failed).mayHaveLeft)
    }

    @Test
    fun `one accepted or unanswered part makes a resend unsafe`() {
        fun parts(vararg states: OutgoingSmsPartState) =
            states.mapIndexed { i, s -> OutgoingSmsPart(OutgoingSmsPartId("m", i), 1, "x", s) }
        assertFalse(carrierPartsMayHaveLeft(parts(OutgoingSmsPartState.FAILED, OutgoingSmsPartState.FAILED)))
        // A refused part means the reader never gets the whole text: failed, manual retry.
        assertFalse(carrierPartsMayHaveLeft(parts(OutgoingSmsPartState.SENT, OutgoingSmsPartState.FAILED)))
        assertFalse(carrierPartsMayHaveLeft(parts(OutgoingSmsPartState.UNKNOWN, OutgoingSmsPartState.FAILED)))
        assertTrue(carrierPartsMayHaveLeft(parts(OutgoingSmsPartState.SENT, OutgoingSmsPartState.UNKNOWN)))
        assertTrue(carrierPartsMayHaveLeft(parts(OutgoingSmsPartState.UNKNOWN)))
    }

    private fun settle(failure: VoipMessageSendResult.Failed, typedMeanwhile: String = ""): ThreadUiState {
        var state = reduceThreadUiState(ThreadUiState(draft = "hello"), ThreadUiEvent.SendStarted)
        assertEquals("", state.draft)
        state = reduceThreadUiState(state, ThreadUiEvent.DraftChanged(typedMeanwhile))
        return reduceThreadUiState(state, ThreadUiEvent.SendSettled("hello", failure.toSendOutcome()))
    }

    @Test
    fun `a failed text without a row returns to the composer and loses nothing`() {
        val failure = VoipMessageSendResult.Failed("Failed")
        assertEquals("hello", settle(failure).draft)
        assertEquals("Failed", settle(failure).visibleSendError)
        assertEquals("hello\nnext", settle(failure, "next").draft)
    }

    @Test
    fun `a text with a retry row or an unknown outcome is not offered twice`() {
        val stored = settle(VoipMessageSendResult.Failed("Failed", storedInThread = true), "next")
        assertEquals("next", stored.draft)
        assertEquals("Failed", stored.visibleSendError)
        assertEquals("", settle(VoipMessageSendResult.Failed("Not confirmed", mayHaveLeft = true)).draft)
    }

    @Test
    fun `the new message dialog waits, then keeps the text with the error`() {
        val ready = NewMessageUiState("carrier:1", "5550100", "hello", selectedRegistration = RegistrationKind.REGISTERED)
        val waiting = reduceNewMessageUiState(ready, NewMessageUiEvent.SendStarted)
        assertNull(waiting.sendPayloadOrNull())
        val failed = reduceNewMessageUiState(waiting, NewMessageUiEvent.SendFailed("Failed"))
        assertEquals("hello", failed.body)
        assertEquals("Failed", failed.visibleErrorText)
        assertTrue(failed.canSend)
    }
}
