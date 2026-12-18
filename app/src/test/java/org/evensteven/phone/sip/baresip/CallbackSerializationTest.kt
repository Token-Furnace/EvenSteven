package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.RegistrationState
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
 * Issue #45 regression harness with a QUEUEING poster: the fake port emits
 * events (synchronously inside `makeCall`, from another thread, or while a
 * recycled handle carries a delayed old-epoch terminal) and nothing may reach
 * the listener until the queued deliveries are drained on the engine thread,
 * in emission order, under the logical key captured for that incarnation.
 * Existing suites cover most of these behaviours under the direct poster;
 * this file pins the poster-confined combinations and release-once counts at
 * close that they do not.
 */
class CallbackSerializationTest {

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

    // Synchronous callbacks emitted inside port.makeCall, before it returns and
    // before the engine inserts the call entry: captured, then delivered after
    // the return, in emission order, under the fresh logical key.
    @Test
    fun synchronousRingingAndConnectedDuringDialDeliveredAfterReturnInOrder() {
        engine.syncAccounts(listOf(account()))
        drainAll()
        listener.logs.clear()
        port.makeCallHook = {
            val epoch = port.epochOf("call-1")
            port.emitCallRinging("call-1", epoch, earlyMedia = true)
            port.emitCallConnected("call-1", epoch, "opus")
        }

        val key = engine.makeCall("acc-1", "sip:bob@example.com")

        assertEquals("call-1", key)
        assertTrue(engine.hasCall("call-1"))
        assertTrue(listener.ringing.isEmpty())
        assertTrue(listener.connected.isEmpty())
        assertEquals(2, queued.size)

        assertTrue(drainOne())
        assertEquals(listOf("call-1:true"), listener.ringing)
        assertTrue(listener.connected.isEmpty())

        assertTrue(drainOne())
        assertEquals(listOf("call-1:opus"), listener.connected)
        assertTrue(engine.hasCall("call-1"))
        assertEquals(1, port.callsMade.size)
    }

    // Same synchronous dial, mandatory-encryption account: ringing, then a
    // held connect, then the queued Encryption event confirms and connects,
    // exactly once and in order.
    @Test
    fun synchronousDialEventsWithMandatoryEncryptionConnectOnceInOrder() {
        engine.syncAccounts(listOf(account(mandatory = true)))
        drainAll()
        listener.logs.clear()
        port.makeCallHook = {
            val epoch = port.epochOf("call-1")
            port.emitCallRinging("call-1", epoch)
            port.emitCallConnected("call-1", epoch, "opus")
            port.emitEncryption("call-1", epoch, SipMediaEncryption.SRTP)
        }

        val key = engine.makeCall("acc-1", "sip:bob@example.com")
        assertEquals("call-1", key)
        assertTrue(listener.ringing.isEmpty() && listener.connected.isEmpty() && listener.encryptions.isEmpty())
        assertEquals(3, queued.size)

        drainAll()

        assertEquals(listOf("call-1:false"), listener.ringing)
        assertEquals(listOf("call-1:opus"), listener.connected)
        assertEquals(1, listener.encryptions.size)
        assertTrue(engine.hasCall("call-1"))
        assertTrue(port.hungUp.isEmpty())
    }

    // A delayed terminal event for the old incarnation sits in the poster
    // queue while the handle is recycled for a new call; delivered after the
    // rebind it must not end (or otherwise touch) the new incarnation.
    @Test
    fun delayedOldEpochTerminalQueuedAcrossReuseDoesNotEndNewIncarnation() {
        val first = startCall("call-1")
        val firstEpoch = port.callEpochs.getValue("call-1")

        // Queue the old incarnation's terminal; do not deliver it yet.
        port.emitCallEnded("call-1", firstEpoch, "stale-bye")
        assertEquals(1, queued.size)
        assertTrue(engine.hasCall(first))

        // End the first incarnation locally, then reuse the native handle.
        assertTrue(engine.hangup(first))
        assertFalse(engine.hasCall(first))
        assertEquals(listOf("$first:local hangup"), listener.ended)
        assertEquals(listOf("call-1"), port.hungUp)

        port.nextCallId = "call-1"
        val second = engine.makeCall("acc-1", "sip:carol@example.com")!!
        val secondEpoch = port.callEpochs.getValue("call-1")
        assertEquals("call-1#$secondEpoch", second)
        assertTrue(engine.hasCall(second))

        // Deliver the delayed old-epoch terminal now.
        drainAll()

        assertTrue(engine.hasCall(second))
        assertFalse(engine.hasCall(first))
        assertEquals(listOf("$first:local hangup"), listener.ended)
        assertTrue(listener.connected.isEmpty())

        // The new incarnation's own terminal still applies, exactly once.
        port.emitCallEnded("call-1", secondEpoch, "remote")
        drainAll()
        assertFalse(engine.hasCall(second))
        assertEquals(listOf("$first:local hangup", "$second:remote"), listener.ended)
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

    // Off-thread emission under a queueing poster: nothing is delivered on
    // the emitting thread; delivery happens only at drain, and the
    // category-only off-thread attribution (no ids/numbers) is logged.
    @Test
    fun offThreadEmissionDeliveredOnlyAtDrainWithCategoryOnlyLog() {
        val key = startCall("call-1")
        val epoch = port.callEpochs.getValue("call-1")
        listener.logs.clear()

        val emitter = Thread { port.emitCallConnected("call-1", epoch, "opus") }
        emitter.start()
        emitter.join()

        assertTrue(listener.connected.isEmpty())
        assertEquals(1, queued.size)

        drainAll()

        assertEquals(listOf("$key:opus"), listener.connected)
        val mismatch = listener.logs.single { it.contains("off-thread") }
        assertTrue(mismatch.contains("CallConnected"))
        assertTrue(mismatch.contains("present"))
        assertFalse(mismatch.contains(key))
        assertFalse(mismatch.contains("bob"))
    }

    // Registration events are poster-confined too: not delivered inline at
    // emission, delivered at drain for the captured attempt, and a superseded
    // attempt captured before a re-register is dropped at delivery.
    @Test
    fun registrationEventPosterConfinedAndSupersededAttemptDropped() {
        engine.syncAccounts(listOf(account()))
        drainAll()
        listener.registrations.clear()

        val attempt = port.attempts.getValue("acc-1")
        port.emit(
            BaresipNativePort.Event.Registration(
                "acc-1", attempt, RegistrationState.REGISTERED, "ok",
            )
        )
        assertTrue(listener.registrations.isEmpty())
        assertEquals(1, queued.size)
        drainAll()
        assertEquals(1, listener.registrations.size)
        assertEquals(RegistrationState.REGISTERED, listener.registrations.single().state)

        listener.registrations.clear()
        port.emitSupersededRegistration("acc-1")
        drainAll()
        assertTrue(listener.registrations.isEmpty())
    }

    // A connected event queued before a local hangup is delivered after the
    // hangup removed the entry: suppressed, no resurrection, one end total.
    @Test
    fun queuedConnectedAfterHangupDoesNotResurrect() {
        val key = startCall("call-1")
        val epoch = port.callEpochs.getValue("call-1")
        port.emitCallConnected("call-1", epoch, "opus")
        assertEquals(1, queued.size)

        assertTrue(engine.hangup(key))
        assertEquals(listOf("$key:local hangup"), listener.ended)
        assertEquals(listOf("call-1"), port.hungUp)

        drainAll()
        assertTrue(listener.connected.isEmpty())
        assertFalse(engine.hasCall(key))
        assertEquals(listOf("$key:local hangup"), listener.ended)
        assertEquals(1, port.hungUp.size)
    }

    // A terminal event queued before a local hangup: the hangup emits the
    // single end; the queued duplicate is suppressed at drain.
    @Test
    fun queuedEndedAfterHangupEmitsExactlyOneEnd() {
        val key = startCall("call-1")
        val epoch = port.callEpochs.getValue("call-1")
        port.emitCallEnded("call-1", epoch, "remote bye")
        assertEquals(1, queued.size)

        assertTrue(engine.hangup(key))
        drainAll()

        assertEquals(1, listener.ended.size)
        assertFalse(engine.hasCall(key))
        assertEquals(listOf("call-1"), port.hungUp)
        assertEquals(1, port.hangupRequests.size)
    }
}
