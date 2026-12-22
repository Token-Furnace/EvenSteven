package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.sip.SipDiagKind
import org.evensteven.phone.sip.SipDiagRecord
import org.evensteven.phone.sip.SipDiagnostics
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Close/shutdown transport-source wiring: extracted verbatim from the
 * app-module RegistrationDiagnosticsWiringTest removal/shutdown test so the
 * close coverage runs without the Linphone SDK (issue #21 criterion 2: close
 * tests without Linphone; slice engine-baresip). Depends on the engine-neutral
 * sip-api SipDiagnostics types only.
 */
class RegistrationDiagnosticsCloseTest {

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
}
