package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RegisterDetailTest {
    @Test
    fun failedAttemptKeepsOperationAndStatusAfterLateRegistrationAndLog() {
        val port = FakeBaresipPort()
        val listener = RecordingVoipListener()
        val engine = BaresipSipEngine(port, listener)
        val account = SipAccount(
            id = "sample", displayName = "Alice", username = "alice",
            password = "fixture", domain = "example.com", port = 5061,
            transport = SipTransport.TLS, mediaEncryption = SipMediaEncryption.SRTP,
            mediaEncryptionMandatory = true, enabled = true,
        )
        port.registerResult = BaresipNativePort.Result.Error(504, "private")
        engine.syncAccounts(listOf(account))
        val stale = port.attempts.getValue(account.id)
        port.emit(BaresipNativePort.Event.Registration(account.id, stale, RegistrationState.REGISTERED))
        port.emit(BaresipNativePort.Event.SipLog("private"))
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
        assertEquals("registration failed (504)", listener.registrations.last().detail)
        // #866/#889: a synchronous register failure schedules its first retry
        // rung immediately (0 ms), so the rung can append its own log line
        // before this assertion on a loaded machine. The suppression line is
        // therefore not necessarily last: assert it happened and that the
        // native text never reached the log at all.
        assertTrue(
            "expected the native diagnostic to be suppressed",
            listener.logs.contains("evensteven: native diagnostic suppressed"),
        )
        assertFalse(
            "the native diagnostic text must never reach the log",
            listener.logs.any { it.contains("private") },
        )
    }
}
