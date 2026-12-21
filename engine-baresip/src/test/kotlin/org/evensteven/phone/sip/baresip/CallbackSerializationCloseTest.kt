package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Close-with-queued-work semantics under the QUEUEING poster: extracted
 * verbatim from the app-module CallbackSerializationTest close test so the
 * close/shutdown coverage runs without the Linphone SDK (issue #21 criterion
 * 2: close tests without Linphone; slice engine-baresip).
 */
class CallbackSerializationCloseTest {

    private lateinit var port: FakeBaresipPort
    private lateinit var listener: RecordingVoipListener
    private lateinit var engine: BaresipSipEngine
    private val queued = mutableListOf<Runnable>()

    @Before
    fun setUp() {
        port = FakeBaresipPort()
        listener = RecordingVoipListener()
        queued.clear()
        engine = BaresipSipEngine(port, listener, eventPoster = { queued += it })
    }

    private fun account(mandatory: Boolean = false) = SipAccount(
        id = "acc-1",
        displayName = "Alice",
        username = "alice",
        password = "secret",
        domain = "example.com",
        port = 5061,
        transport = SipTransport.TLS,
        mediaEncryption = SipMediaEncryption.SRTP,
        mediaEncryptionMandatory = mandatory,
        enabled = true,
    )

    private fun drainOne(): Boolean {
        if (queued.isEmpty()) return false
        queued.removeAt(0).run()
        return true
    }

    private fun drainAll() {
        while (drainOne()) Unit
    }

    private fun startCall(callId: String = "call-1", mandatory: Boolean = false): String {
        engine.syncAccounts(listOf(account(mandatory)))
        drainAll()
        listener.logs.clear()
        port.nextCallId = callId
        val key = engine.makeCall("acc-1", "sip:bob@example.com")
        assertNotNull("call was not started", key)
        return key!!
    }

    // Close with queued-but-undelivered work: every queued delivery is
    // dropped, each live call is hung up on the port exactly once (an already
    // ended call is not hung up again), shutdown runs once, and a repeat
    // close/shutdown is a no-op.
    @Test
    fun closeWithPendingQueuedEventsDropsAllAndReleasesExactlyOnce() {
        val first = startCall("call-1")
        val firstEpoch = port.callEpochs.getValue("call-1")
        port.nextCallId = "call-2"
        val second = engine.makeCall("acc-1", "sip:carol@example.com")!!
        val secondEpoch = port.callEpochs.getValue("call-2")

        // End the first call normally (delivered), queue pending work for the second.
        port.emitCallEnded("call-1", firstEpoch, "normal")
        drainAll()
        assertEquals(listOf("$first:normal"), listener.ended)
        port.emitCallRinging("call-2", secondEpoch)
        port.emitCallConnected("call-2", secondEpoch, "opus")
        assertEquals(2, queued.size)
        assertTrue(listener.ringing.isEmpty() && listener.connected.isEmpty())

        engine.close()

        assertEquals(listOf("call-2" to secondEpoch), port.hangupRequests)
        assertEquals(listOf("call-2"), port.hungUp)
        assertEquals(listOf("acc-1"), port.removed)
        assertEquals(1, port.shutdownCount)
        assertFalse(engine.hasCall(second))

        drainAll()
        assertTrue(listener.ringing.isEmpty())
        assertTrue(listener.connected.isEmpty())
        assertEquals(listOf("$first:normal"), listener.ended)

        // Double close / shutdown: no second hangup, removal or shutdown.
        engine.close()
        assertTrue(engine.shutdown())
        assertEquals(listOf("call-2" to secondEpoch), port.hangupRequests)
        assertEquals(listOf("acc-1"), port.removed)
        assertEquals(1, port.shutdownCount)

        // Events emitted after close go to the detached (empty) listener.
        val queuedAfterClose = queued.size
        port.emitCallEnded("call-2", secondEpoch, "late")
        assertEquals(queuedAfterClose, queued.size)
        drainAll()
        assertEquals(listOf("$first:normal"), listener.ended)
    }
}
