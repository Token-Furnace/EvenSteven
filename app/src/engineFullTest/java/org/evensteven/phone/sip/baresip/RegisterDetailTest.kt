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
        // #866: a synchronous register failure schedules its first retry rung
        // at 0 ms on the engine's default shared executor. Capturing the
        // scheduler (the BaresipKeepaliveWiringTest pattern) keeps that rung
        // from ever firing here: with the default inline eventPoster it
        // would re-register on a background thread concurrently with the
        // emits and assertions below, racing the fake port and engine maps.
        val scheduled = mutableListOf<Pair<Runnable, Long>>()
        val engine = BaresipSipEngine(
            port,
            listener,
            delayedScheduler = { runnable, delayMs -> scheduled += runnable to delayMs },
        )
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
        // The 0 ms #866 rung was captured, never fired: this test pins only
        // the synchronous failure and the stale-event/log suppression above,
        // with no background thread mutating registrations or logs.
        assertEquals(listOf(0L), scheduled.map { it.second })
        engine.close()
    }
}
