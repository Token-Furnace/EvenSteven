package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipDialogEvidence
import org.evensteven.phone.model.SipDialogMedia
import org.evensteven.phone.model.SipDialogProofOutcome
import org.evensteven.phone.model.SipDialogProofUnknown
import org.evensteven.phone.model.SipDialogSignaling
import org.evensteven.phone.model.SipDialogTeardown
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.evaluateSipDialogProof
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Issue #54 opt-in integration fixture (baresip, JVM fake port).
 *
 * Drives one call through register/sync -> outgoing -> ringing ->
 * connected -> SRTP encryption -> stats -> hangup and assembles the
 * sanitized evidence segments the correlator consumes. The
 * authenticated-SOCKS5-TLS segment is operator-attested fixture
 * configuration: this JVM harness proves the correlation logic and the
 * engine event sequence, while a device fixture must attest the real
 * signaling path. The native Linphone SDK cannot run on the JVM, so
 * that path stays unsupported here (see SipDialogProofTest).
 */
class SipDialogProofFixtureTest {

    private lateinit var port: FakeBaresipPort
    private lateinit var listener: RecordingVoipListener
    private lateinit var engine: BaresipSipEngine

    @Before
    fun setUp() {
        port = FakeBaresipPort()
        listener = RecordingVoipListener()
        engine = BaresipSipEngine(port, listener)
    }

    private fun mandatoryAccount() = SipAccount(
        id = "acc-1", displayName = "Alice", username = "alice",
        password = "secret", domain = "example.com", port = 5061,
        transport = SipTransport.TLS, mediaEncryption = SipMediaEncryption.SRTP,
        mediaEncryptionMandatory = true, enabled = true,
    )

    private fun driveCall(
        stats: BaresipNativePort.CallStats,
        hangupAtEnd: Boolean = true,
    ): SipDialogEvidence {
        engine.syncAccounts(listOf(mandatoryAccount()))
        port.nextCallId = "dlg-1"
        val key = checkNotNull(engine.makeCall("acc-1", "sip:bob@example.com")) {
            "makeCall refused"
        }
        port.stats = stats.copy(sipCallId = key)
        port.emitCallRinging(key, port.epochOf(key))
        port.emitCallConnected(key, port.epochOf(key), "opus")
        port.emitEncryption(key, port.epochOf(key), SipMediaEncryption.SRTP)

        val snapshot = checkNotNull(engine.getCallStats(key)) { "no call stats" }
        val signaling = SipDialogSignaling(
            dialogId = key,
            authenticatedTlsViaSocks5 = true,
            answered = listener.connected.any { it.startsWith("$key:") },
        )
        val media = SipDialogMedia(
            dialogId = key,
            relaySelected = snapshot.iceState == "RelayConnection",
            protectedOutbound =
                snapshot.encryption.contains("SRTP") && snapshot.packetsSent > 0,
            protectedInbound =
                snapshot.encryption.contains("SRTP") && snapshot.packetsRecv > 0,
        )
        if (hangupAtEnd) engine.hangup(key)
        val teardown = SipDialogTeardown(
            dialogId = key,
            complete = listener.ended.any { it.startsWith("$key:") },
        )
        return SipDialogEvidence(signaling = signaling, media = media, teardown = teardown)
    }

    private fun relayStats() =
        FakeBaresipPort.defaultStats().copy(iceState = "RelayConnection")

    @Test
    fun acceptedRunThroughFakePortCorrelatesOnOneDialog() {
        val evidence = driveCall(relayStats())
        val outcome = evaluateSipDialogProof(evidence)
        assertTrue("expected Accepted but was $outcome", outcome is SipDialogProofOutcome.Accepted)
        assertEquals(
            evidence.signaling!!.dialogId,
            (outcome as SipDialogProofOutcome.Accepted).dialogId
        )
        val dialogId = evidence.signaling!!.dialogId
        assertTrue(listener.connected.any { it.startsWith("$dialogId:") })
        assertTrue(listener.ended.any { it.startsWith("$dialogId:") })
    }

    @Test
    fun oneWayAudioControlIsRejected() {
        val evidence = driveCall(relayStats().copy(packetsRecv = 0))
        assertEquals(
            SipDialogProofOutcome.Unknown(SipDialogProofUnknown.ONE_WAY_MEDIA),
            evaluateSipDialogProof(evidence)
        )
    }

    @Test
    fun directMediaControlIsRejected() {
        val evidence = driveCall(relayStats().copy(iceState = "HostConnection"))
        assertEquals(
            SipDialogProofOutcome.Unknown(SipDialogProofUnknown.DIRECT_MEDIA_NOT_RELAYED),
            evaluateSipDialogProof(evidence)
        )
    }

    @Test
    fun mismatchedDialogControlIsRejected() {
        val evidence = driveCall(relayStats())
        val tampered = evidence.copy(
            media = evidence.media!!.copy(dialogId = "some-other-dialog")
        )
        assertEquals(
            SipDialogProofOutcome.Unknown(SipDialogProofUnknown.DIALOG_MISMATCH),
            evaluateSipDialogProof(tampered)
        )
    }

    @Test
    fun incompleteTeardownControlIsRejected() {
        val evidence = driveCall(relayStats(), hangupAtEnd = false)
        assertEquals(
            SipDialogProofOutcome.Unknown(SipDialogProofUnknown.INCOMPLETE_TEARDOWN),
            evaluateSipDialogProof(evidence)
        )
    }

    @Test
    fun registrationOnlyControlIsRejected() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        val evidence = SipDialogEvidence(registrationOnly = true)
        assertEquals(
            SipDialogProofOutcome.Unknown(SipDialogProofUnknown.REGISTRATION_ONLY),
            evaluateSipDialogProof(evidence)
        )
    }
}
