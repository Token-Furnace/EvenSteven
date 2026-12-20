package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.sip.SipDiagKind
import org.evensteven.phone.sip.SipDiagRecord
import org.evensteven.phone.sip.SipDiagnostics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #755 REDIRECT: the baresip engine must emit the same engine-neutral
 * diagnostic shape as Linphone at the same seams, so one B5-style run can
 * discriminate the red-team 7.4 hypotheses. Instrumentation only: no
 * keepalive or registration behavior is asserted here.
 */
class RegistrationDiagnosticsWiringTest {

    private val records = mutableListOf<SipDiagRecord>()
    private var now = 1_000L
    private val diag = SipDiagnostics(nowMs = { now }, emit = { records += it })
    private val port = FakeBaresipPort()
    private val listener = RecordingVoipListener()
    private val engine = BaresipSipEngine(port, listener, diagnostics = diag)

    private fun account(id: String = "acc-uuid-1234") = SipAccount(
        id = id,
        displayName = "Alice",
        username = "alice",
        password = "secret",
        domain = "pbx.example",
        port = 5061,
        transport = SipTransport.TLS,
        mediaEncryption = SipMediaEncryption.SRTP,
        mediaEncryptionMandatory = true,
    )

    private fun fields(record: SipDiagRecord): Map<String, String> = record.fields.toMap()

    @Test
    fun accountApplyAndAcceptedRegistrationAreRecorded() {
        engine.syncAccounts(listOf(account()))
        now = 2_000L
        port.emit(
            BaresipNativePort.Event.Registration(
                "acc-uuid-1234", port.attempts.getValue("acc-uuid-1234"),
                RegistrationState.REGISTERED, "200 OK",
            )
        )

        val applied = records.first { it.kind == SipDiagKind.ACCOUNT }
        assertEquals("baresip", fields(applied)["engine"])
        assertEquals("direct", fields(applied)["route"])
        assertEquals("TLS", fields(applied)["transport"])

        val registration = records.first { it.kind == SipDiagKind.REGISTRATION }
        assertEquals("registered", fields(registration)["state"])
        assertEquals("200 OK", fields(registration)["detail"])
        // An accepted REGISTER is proof of a usable signaling path.
        assertTrue(records.any { it.kind == SipDiagKind.TRANSPORT && fields(it)["state"] == "opened" })
    }

    @Test
    fun everyRefreshTriggerIsRecorded() {
        engine.syncAccounts(listOf(account()))
        engine.refreshRegistrations()
        engine.onNetworkAvailable()
        engine.onPushWake()
        engine.onAppForeground()

        val triggers = records.filter { it.kind == SipDiagKind.REFRESH }
            .map { fields(it)["trigger"] }
        assertTrue(triggers.contains("initial"))
        assertTrue(triggers.contains("app_refresh"))
        assertTrue(triggers.contains("network_change"))
        assertTrue(triggers.contains("push_wake"))
        assertTrue(triggers.contains("foreground"))
    }

    @Test
    fun removalAndShutdownNameWhoClosedTheTransport() {
        engine.syncAccounts(listOf(account(id = "acc-a"), account(id = "acc-b")))
        now = 2_000L
        port.emit(
            BaresipNativePort.Event.Registration(
                "acc-a", port.attempts.getValue("acc-a"), RegistrationState.REGISTERED, "200 OK",
            )
        )
        engine.syncAccounts(listOf(account(id = "acc-b")))
        engine.shutdown()

        val sources = records.filter { it.kind == SipDiagKind.TRANSPORT }
            .mapNotNull { fields(it)["source"] }
        assertTrue(sources.contains("engine_policy"))
        assertTrue(sources.contains("engine_lifetime"))
    }

    @Test
    fun failureRecordCarriesClassifiedTransportVerdict() {
        engine.syncAccounts(listOf(account()))
        now = 2_000L
        port.emit(
            BaresipNativePort.Event.Registration(
                "acc-uuid-1234", port.attempts.getValue("acc-uuid-1234"),
                RegistrationState.ERROR, "110 Connection timed out",
            )
        )

        val transport = records.last { it.kind == SipDiagKind.TRANSPORT }
        assertEquals("suspect", fields(transport)["state"])
        assertEquals("socket_error", fields(transport)["source"])
    }

    @Test
    fun removeAllResetsTransportDiagnostics() {
        // ccpump defect 3 (PR #758): removeAll is an account reset; the
        // recorder must drop the account's transport state with it, or a
        // later since_open_ms spans the reset and misleads B5 analysis.
        engine.syncAccounts(listOf(account()))
        now = 1_500L
        port.emit(
            BaresipNativePort.Event.Registration(
                "acc-uuid-1234", port.attempts.getValue("acc-uuid-1234"),
                RegistrationState.REGISTERED, "200 OK",
            )
        )
        engine.removeAll()
        val closed = records.last { it.kind == SipDiagKind.TRANSPORT }
        assertEquals("closed", fields(closed)["state"])
        assertEquals("engine_policy", fields(closed)["source"])

        engine.syncAccounts(listOf(account()))
        now = 2_000_000L
        port.emit(
            BaresipNativePort.Event.Registration(
                "acc-uuid-1234", port.attempts.getValue("acc-uuid-1234"),
                RegistrationState.REGISTERED, "200 OK",
            )
        )
        now = 2_500_000L
        port.emit(
            BaresipNativePort.Event.Registration(
                "acc-uuid-1234", port.attempts.getValue("acc-uuid-1234"),
                RegistrationState.ERROR, "110 Connection timed out",
            )
        )
        val suspect = records.last { it.kind == SipDiagKind.TRANSPORT }
        assertEquals("suspect", fields(suspect)["state"])
        // Measured from the post-reset open at t=2_000_000, not the stale one.
        assertEquals("500000", fields(suspect)["since_open_ms"])
    }

    @Test
    fun renderedLinesStaySingleAndSecretFree() {
        engine.syncAccounts(listOf(account()))
        port.emit(
            BaresipNativePort.Event.Registration(
                "acc-uuid-1234", port.attempts.getValue("acc-uuid-1234"),
                RegistrationState.ERROR, "line1\nline2",
            )
        )
        records.map { it.render() }.forEach { line ->
            assertFalse(line.contains('\n'))
            assertFalse(line.contains("secret"))
            assertTrue(line.startsWith("diag "))
        }
    }
}
