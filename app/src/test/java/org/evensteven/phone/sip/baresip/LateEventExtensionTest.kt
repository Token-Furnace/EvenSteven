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
 * Additional cases beyond the two LateEventTest cases: every
 * call-scoped callback after termination (hold, encryption, video,
 * ringing) must be suppressed, the mandatory-encryption hangup must be
 * reentrancy-safe and fire exactly once, and valid pre-termination
 * events must still be forwarded.
 */
class LateEventExtensionTest {

    private lateinit var port: FakeBaresipPort
    private lateinit var listener: RecordingVoipListener
    private lateinit var engine: BaresipSipEngine

    @Before
    fun setUp() {
        port = FakeBaresipPort()
        listener = RecordingVoipListener()
        engine = BaresipSipEngine(port, listener)
    }

    private fun account(mandatory: Boolean = true) = SipAccount(
        id = "acc-1", displayName = "Alice", username = "alice",
        password = "secret", domain = "example.com", port = 5061,
        transport = SipTransport.TLS, mediaEncryption = SipMediaEncryption.SRTP,
        mediaEncryptionMandatory = mandatory, enabled = true,
    )

    private fun startCall(mandatory: Boolean = true): String {
        engine.syncAccounts(listOf(account(mandatory)))
        val key = engine.makeCall("acc-1", "sip:bob@example.com")
        assertNotNull(key); return key!!
    }

    @Test fun localHangupEndsOnceEvenWhenNativeEndArrivesLater() {
        val key = startCall()
        port.emit(BaresipNativePort.Event.CallConnected(key, "opus"))

        assertTrue(engine.hangup(key))
        assertFalse(engine.hasCall(key))
        assertEquals(listOf("$key:local hangup"), listener.ended)

        port.emit(BaresipNativePort.Event.CallEnded(key, "normal"))
        assertFalse(engine.hangup(key))
        assertEquals(listOf(key), port.hungUp)
        assertEquals(listOf("$key:local hangup"), listener.ended)
    }

    @Test fun lateConnectedAfterLocalHangupDoesNotResurrectOrRepeatTeardown() {
        val key = startCall()
        port.emit(BaresipNativePort.Event.CallRinging(key, false))

        assertTrue(engine.hangup(key))
        assertFalse(engine.hasCall(key))
        assertEquals(listOf("$key:local hangup"), listener.ended)
        assertEquals(listOf(key), port.hungUp)

        port.emit(BaresipNativePort.Event.CallConnected(key, "opus"))
        port.emit(BaresipNativePort.Event.CallEnded(key, "normal"))

        assertTrue("late connected must not resurrect the call", listener.connected.isEmpty())
        assertFalse(engine.hasCall(key))
        assertEquals(listOf("$key:local hangup"), listener.ended)
        assertEquals(listOf(key), port.hungUp)
    }

    @Test fun reentrantHangupKeepsTheNativeEndReason() {
        val key = startCall()
        port.hangupReentersEnd = true

        assertTrue(engine.hangup(key))
        assertEquals(listOf("$key:normal"), listener.ended)
        assertFalse(engine.hasCall(key))
    }

    @Test fun failedHangupLeavesCallAvailableForNativeEnd() {
        val key = startCall()
        port.hangupResult = BaresipNativePort.Result.Error(1, "failed")

        assertFalse(engine.hangup(key))
        assertTrue(engine.hasCall(key))
        assertTrue(listener.ended.isEmpty())

        port.emit(BaresipNativePort.Event.CallEnded(key, "remote"))
        assertEquals(listOf("$key:remote"), listener.ended)
    }

    @Test fun lateRemoteHoldAfterEndSuppressed() {
        val key = startCall()
        port.emit(BaresipNativePort.Event.CallEnded(key, "normal"))
        port.emit(BaresipNativePort.Event.RemoteHold(key, true))
        assertTrue(listener.remoteHold.isEmpty())
        assertEquals(1, listener.ended.size)
    }

    @Test fun lateRingingAfterEndSuppressed() {
        val key = startCall()
        port.emit(BaresipNativePort.Event.CallEnded(key, "normal"))
        port.emit(BaresipNativePort.Event.CallRinging(key, false))
        assertTrue(listener.ringing.isEmpty())
    }

    @Test fun lateEncryptionAfterEndSuppressedAndNoSecondHangup() {
        val key = startCall()
        port.emit(BaresipNativePort.Event.CallEnded(key, "normal"))
        port.emit(BaresipNativePort.Event.Encryption(key, SipMediaEncryption.NONE))
        assertTrue(listener.encryptions.isEmpty())
        assertTrue("no mandatory hangup for a dead call", port.hungUp.isEmpty())
        assertEquals(1, listener.ended.size)
    }

    @Test fun lateVideoStateAfterEndSuppressed() {
        val key = startCall()
        port.emit(BaresipNativePort.Event.CallEnded(key, "normal"))
        port.emit(BaresipNativePort.Event.VideoState(key, true, false, false, false))
        assertTrue(listener.videoStates.isEmpty())
    }

    @Test fun mandatoryEncryptionTerminatedExactlyOnceUnderReentry() {
        val key = startCall()
        // Port re-enters synchronously with CallEnded during hangup.
        port.hangupReentersEnd = true
        port.emit(BaresipNativePort.Event.Encryption(key, SipMediaEncryption.NONE))
        assertEquals(listOf(key), port.hungUp)
        assertEquals("exactly one end", listOf("$key:unencrypted media rejected").size, listener.ended.size)
        assertEquals(listOf("$key:unencrypted media rejected"), listener.ended)
        assertFalse(engine.hasCall(key))
    }

    @Test fun validEventsBeforeEndStillForwarded() {
        val key = startCall()
        port.emit(BaresipNativePort.Event.CallRinging(key, false))
        port.emit(BaresipNativePort.Event.CallConnected(key, "opus"))
        port.emit(BaresipNativePort.Event.RemoteHold(key, true))
        port.emit(BaresipNativePort.Event.Encryption(key, SipMediaEncryption.SRTP, verified = true, sasToken = "1234"))
        port.emit(BaresipNativePort.Event.VideoState(key, true, false, false, false))
        assertEquals(listOf("$key:false"), listener.ringing)
        assertEquals(listOf("$key:opus"), listener.connected)
        assertEquals(listOf(key to true), listener.remoteHold)
        assertEquals(listOf(Triple(key, SipMediaEncryption.SRTP, true)), listener.encryptions)
        assertEquals(1, listener.videoStates.size)
        assertTrue(port.hungUp.isEmpty())
    }

    @Test fun unknownCallEventsNeverEndOrConnect() {
        port.emit(BaresipNativePort.Event.CallEnded("ghost", "normal"))
        port.emit(BaresipNativePort.Event.CallConnected("ghost", "opus"))
        assertTrue(listener.ended.isEmpty())
        assertTrue(listener.connected.isEmpty())
    }

    @Test fun unknownCapabilitiesCannotRegisterMandatoryAccount() {
        port.caps = BaresipNativePort.Capabilities()
        engine.syncAccounts(listOf(account()))
        assertTrue(port.added.isEmpty())
    }

    @Test fun accountDescriptionOmitsCredentials() {
        engine.syncAccounts(listOf(account()))
        assertEquals("Account(redacted)", port.added.single().toString())
    }

    @Test fun staleIncomingAfterAccountRemovalIsRejected() {
        engine.syncAccounts(listOf(account()))
        engine.syncAccounts(emptyList())
        port.emit(BaresipNativePort.Event.IncomingCall("gone", "acc-1", "101", "Bob", false))
        assertTrue(listener.incoming.isEmpty())
        assertEquals(listOf("gone"), port.hungUp)
    }

    @Test fun closeIsFinalAndStopsIncomingEvents() {
        engine.syncAccounts(listOf(account()))
        engine.close()
        engine.close()
        engine.syncAccounts(listOf(account()))
        port.emit(BaresipNativePort.Event.IncomingCall("late", "acc-1", "101", "Bob", false))
        assertEquals(1, port.shutdownCount)
        assertEquals(1, port.added.size)
        assertTrue(listener.incoming.isEmpty())
    }
}
