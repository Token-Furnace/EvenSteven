package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.junit.Assert.assertEquals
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
        assertEquals("evensteven: native diagnostic suppressed", listener.logs.last())
    }
}
