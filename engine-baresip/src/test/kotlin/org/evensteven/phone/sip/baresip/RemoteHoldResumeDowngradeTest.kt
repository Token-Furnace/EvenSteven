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
 * Issue #50 R4: baresip remote-resume downgrade.
 *
 * A remote hold release (RemoteHold(false)) on a mandatory-SRTP call resets
 * the encryption confirmation ([BaresipSipEngine] line 1954, "remote resume
 * is also a renegotiation"); the following Encryption(NONE) must terminate
 * the call exactly once via `handleEncryption` -> `EncryptionGuard.decide`
 * -> `terminateForEncryption`, with no unprotected connect and no duplicate
 * on a repeated NONE event.
 *
 * Host-runnable JVM test (engine-baresip is a java-library JUnit module).
 */
class RemoteHoldResumeDowngradeTest {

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

    private fun startCall(): String {
        engine.syncAccounts(listOf(account(true)))
        val key = engine.makeCall("acc-1", "sip:bob@example.com")
        assertNotNull(key); return key!!
    }

    @Test fun remoteHoldReleaseThenEncryptionNoneTerminatesOnceAndNoDuplicate() {
        val key = startCall()
        val epoch = port.epochOf(key)

        // Establish the mandatory-SRTP call: connect is held pending the
        // matching encryption, then a matching SRTP encryption confirms it.
        port.emitCallConnected(key, epoch, "opus")
        assertTrue(listener.connected.isEmpty()) // gated pending encryption
        port.emitEncryption(key, epoch, SipMediaEncryption.SRTP, verified = true, sasToken = "1234")
        assertEquals(listOf("$key:opus"), listener.connected)
        assertEquals(1, listener.encryptions.size)
        assertTrue(engine.hasCall(key))

        // Remote hold release: remote resume is a renegotiation, so the stale
        // confirmation is dropped (line 1954) and onRemoteHoldChanged is forwarded.
        port.emitRemoteHold(key, epoch, false)
        assertEquals(listOf(key to false), listener.remoteHold)

        // Encryption downgraded to NONE on a mandatory call: terminate exactly once.
        port.emitEncryption(key, epoch, SipMediaEncryption.NONE)
        assertFalse(engine.hasCall(key))
        assertEquals(listOf(key), port.hungUp)
        assertEquals(listOf("$key:unencrypted media rejected"), listener.ended)
        assertEquals(1, listener.ended.size)

        // A repeated NONE event must not terminate again (entry already removed;
        // stale translation suppressed as "late encryption for ended call").
        port.emitEncryption(key, epoch, SipMediaEncryption.NONE)
        assertEquals(listOf(key), port.hungUp) // still exactly one hangup
        assertEquals(listOf("$key:unencrypted media rejected"), listener.ended) // still exactly one end
        assertEquals(1, port.hungUp.size)
        assertEquals(1, listener.ended.size)
        assertFalse(engine.hasCall(key))
    }

    @Test fun remoteHoldHoldThenReleaseDoesNotTerminateWhenEncryptionStaysSrtp() {
        val key = startCall()
        val epoch = port.epochOf(key)

        port.emitCallConnected(key, epoch, "opus")
        port.emitEncryption(key, epoch, SipMediaEncryption.SRTP, verified = true, sasToken = "1234")
        assertEquals(listOf("$key:opus"), listener.connected)

        port.emitRemoteHold(key, epoch, true)
        port.emitRemoteHold(key, epoch, false)
        port.emitEncryption(key, epoch, SipMediaEncryption.SRTP, verified = true, sasToken = "1234")

        assertTrue(engine.hasCall(key))
        assertTrue(port.hungUp.isEmpty())
        assertTrue(listener.ended.isEmpty())
    }
}
