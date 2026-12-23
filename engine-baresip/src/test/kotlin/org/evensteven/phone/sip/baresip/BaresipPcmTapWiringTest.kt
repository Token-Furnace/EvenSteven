package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.PcmTapSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * #834 G1: BaresipSipEngine PCM tap wiring pins.
 *
 * - the sink attaches to the port only for a live call, with that call's
 *   native dialog id;
 * - detach, native call end and removeAll all stop the port tap exactly
 *   once (idempotent detach included);
 * - a port that cannot tap reports unsupported and leaves nothing running;
 * - an unknown call key never starts a tap.
 */
class BaresipPcmTapWiringTest {

    private lateinit var port: FakeBaresipPort
    private lateinit var listener: RecordingVoipListener
    private lateinit var engine: BaresipSipEngine

    private class RecordingSink : PcmTapSink {
        var started = 0
        var stopped = 0
        override fun tapStarted(callKey: String) {
            started++
        }
        override fun onPcmFrames(
            callKey: String,
            direction: PcmTapDirection,
            samples: ShortArray,
            sampleRateHz: Int,
        ) = Unit
        override fun tapStopped(callKey: String) {
            stopped++
        }
    }

    @Before
    fun setUp() {
        port = FakeBaresipPort()
        listener = RecordingVoipListener()
        engine = BaresipSipEngine(port, listener)
    }

    private fun account() = SipAccount(
        id = "acc-1",
        displayName = "Alice",
        username = "alice",
        password = "secret",
        domain = "example.com",
        port = 5061,
        transport = SipTransport.TLS,
        mediaEncryption = SipMediaEncryption.SRTP,
        mediaEncryptionMandatory = true,
        enabled = true,
    )

    private fun startCall(): String {
        engine.syncAccounts(listOf(account()))
        val key = engine.makeCall("acc-1", "sip:bob@example.com")
        assertNotNull("call was not started", key)
        return key!!
    }

    @Test
    fun attachStartsThePortTapWithTheNativeDialogId() {
        val key = startCall()
        val sink = RecordingSink()
        engine.setPcmTapSink(key, sink)
        assertEquals(1, port.pcmTapsStarted.size)
        val (tapKey, nativeId, tapSink) = port.pcmTapsStarted.single()
        assertEquals(key, tapKey)
        assertEquals(port.nextCallId, nativeId)
        assertTrue(tapSink === sink)
        assertTrue(port.pcmTapsStopped.isEmpty())
    }

    @Test
    fun detachStopsOnceAndIsIdempotent() {
        val key = startCall()
        engine.setPcmTapSink(key, RecordingSink())
        engine.setPcmTapSink(key, null)
        engine.setPcmTapSink(key, null)
        assertEquals(listOf(key), port.pcmTapsStopped)
    }

    @Test
    fun nativeCallEndStopsTheTap() {
        val key = startCall()
        engine.setPcmTapSink(key, RecordingSink())
        port.emitCallEnded(key, port.epochOf(key), "normal")
        assertEquals(listOf(key), port.pcmTapsStopped)
    }

    @Test
    fun removeAllStopsEveryTap() {
        val key = startCall()
        engine.setPcmTapSink(key, RecordingSink())
        engine.removeAll()
        assertTrue(key in port.pcmTapsStopped)
    }

    @Test
    fun unsupportedPortLeavesNothingRunning() {
        port.pcmTapStartResult = false
        val key = startCall()
        engine.setPcmTapSink(key, RecordingSink())
        assertTrue(port.pcmTapsStarted.isEmpty())
        // No tap was started, so teardown must not try to stop one.
        port.emitCallEnded(key, port.epochOf(key), "normal")
        assertTrue(port.pcmTapsStopped.isEmpty())
    }

    @Test
    fun unknownCallKeyNeverStartsATap() {
        val sink = RecordingSink()
        engine.setPcmTapSink("no-such-call", sink)
        assertTrue(port.pcmTapsStarted.isEmpty())
        assertFalse(engine.hasCall("no-such-call"))
    }

    @Test
    fun reattachingReplacesTheTapInsteadOfDuplicating() {
        val key = startCall()
        engine.setPcmTapSink(key, RecordingSink())
        engine.setPcmTapSink(key, RecordingSink())
        // One drainer per key: the first tap was stopped before the second.
        assertEquals(2, port.pcmTapsStarted.size)
        assertEquals(listOf(key), port.pcmTapsStopped)
    }
}
