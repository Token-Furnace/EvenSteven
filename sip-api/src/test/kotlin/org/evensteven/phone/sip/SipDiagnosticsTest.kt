package org.evensteven.phone.sip

import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #755 REDIRECT: instrumentation only. These tests pin the record shape
 * and completeness both engines must produce so ONE B5-style run can
 * discriminate the red-team 7.4 hypotheses. No keepalive or registration
 * behavior is involved.
 */
class SipDiagnosticsTest {

    private val records = mutableListOf<SipDiagRecord>()
    private var now = 1_000L
    private val diag = SipDiagnostics(nowMs = { now }, emit = { records += it })

    private fun account(
        id: String = "acc-uuid-1234",
        transport: SipTransport = SipTransport.TLS,
        expiry: Int = 120,
        keepAlive: Int = 25,
        tailscale: Boolean = false,
    ) = SipAccount(
        id = id,
        displayName = "Alice",
        username = "alice",
        password = "super-secret",
        domain = "pbx.example",
        port = 5061,
        transport = transport,
        registerExpirySec = expiry,
        keepAliveIntervalSec = keepAlive,
        useEmbeddedTailscale = tailscale,
    )

    // ---------------------------------------------------------- classifiers

    @Test
    fun transportFailureClassificationIsConservative() {
        val table = listOf(
            "110 Connection timed out" to TransportFailure(TransportState.SUSPECT, TransportCloseSource.SOCKET_ERROR),
            "503 io error" to TransportFailure(TransportState.SUSPECT, TransportCloseSource.SOCKET_ERROR),
            "SIP 408 Request Timeout" to TransportFailure(TransportState.SUSPECT, TransportCloseSource.SOCKET_ERROR),
            "SIP 503 Service Unavailable" to TransportFailure(TransportState.SUSPECT, TransportCloseSource.UNKNOWN),
            "SIP 403 Forbidden" to TransportFailure(TransportState.SUSPECT, TransportCloseSource.UNKNOWN),
            "Connection reset by peer" to TransportFailure(TransportState.CLOSED, TransportCloseSource.SOCKET_ERROR),
            "closed by remote" to TransportFailure(TransportState.CLOSED, TransportCloseSource.SERVER_CLOSED),
            "server shutdown" to TransportFailure(TransportState.CLOSED, TransportCloseSource.SERVER_CLOSED),
            "unexpected failure" to TransportFailure(TransportState.SUSPECT, TransportCloseSource.UNKNOWN),
            "" to TransportFailure(TransportState.SUSPECT, TransportCloseSource.UNKNOWN),
        )
        table.forEach { (detail, expected) ->
            assertEquals("detail='$detail'", expected, classifyTransportFailure(detail))
        }
    }

    @Test
    fun routeClassIsPerAccount() {
        assertEquals("tsnet-relay", routeClassOf(account(tailscale = true)))
        assertEquals("direct", routeClassOf(account()))
    }

    // ---------------------------------------------------------------- clock

    @Test
    fun clockKeepsEachDimensionSeparately() {
        val clock = SipDiagnosticsClock()
        clock.mark(SipDiagMarker.USER_INTERACTION, 10_000L)
        clock.mark(SipDiagMarker.SCREEN_OFF, 25_000L)

        assertEquals(20_000L, clock.ageMs(SipDiagMarker.USER_INTERACTION, 30_000L))
        assertEquals(5_000L, clock.ageMs(SipDiagMarker.SCREEN_OFF, 30_000L))
        assertEquals(null, clock.ageMs(SipDiagMarker.BACKGROUND, 30_000L))
        // Never negative, even if the caller's clock steps backwards.
        assertEquals(0L, clock.ageMs(SipDiagMarker.SCREEN_OFF, 1_000L))
        assertEquals(
            listOf(SipDiagMarker.USER_INTERACTION to 20_000L, SipDiagMarker.SCREEN_OFF to 5_000L),
            clock.ages(30_000L),
        )
    }

    @Test
    fun markerRecordCarriesEveryKnownAge() {
        now = 1_000L
        diag.mark(SipDiagMarker.USER_INTERACTION)
        now = 5_000L
        diag.mark(SipDiagMarker.SCREEN_OFF)

        val last = records.last()
        assertEquals(SipDiagKind.CLOCK, last.kind)
        assertEquals(
            listOf(
                "marker" to "screen_off",
                "user_interaction_age_ms" to "4000",
                "screen_off_age_ms" to "0",
            ),
            last.fields,
        )
    }

    // --------------------------------------------------------- registrations

    @Test
    fun acceptedRegistrationOpensTransportAndRecordsIntervals() {
        val id = account().id
        now = 1_000L
        diag.registrationChanged("baresip", id, RegistrationState.REGISTERED, "200 OK")

        now = 109_000L
        diag.registrationChanged("baresip", id, RegistrationState.REGISTERED, "200 OK")

        val registrations = records.filter { it.kind == SipDiagKind.REGISTRATION }
        assertEquals(2, registrations.size)
        assertEquals(
            listOf(
                "engine" to "baresip",
                "state" to "registered",
                "detail" to "200 OK",
                "since_ok_ms" to "108000",
                "since_last_reg_ms" to "108000",
                "req_exp_s" to "?",
                "granted_exp_s" to "?",
            ),
            registrations.last().fields,
        )
        // Transport opens once, not on every accepted refresh.
        assertEquals(1, records.count { it.kind == SipDiagKind.TRANSPORT })
    }

    @Test
    fun transportFailureIsSuspectedThenReopened() {
        val id = account().id
        now = 1_000L
        diag.registrationChanged("baresip", id, RegistrationState.REGISTERED, "200 OK")
        now = 2_000L
        diag.registrationChanged("baresip", id, RegistrationState.ERROR, "110 Connection timed out")
        // Same verdict again: no duplicate transport record.
        now = 3_000L
        diag.registrationChanged("baresip", id, RegistrationState.ERROR, "110 Connection timed out")
        now = 4_000L
        diag.registrationChanged("baresip", id, RegistrationState.REGISTERED, "200 OK")

        val transport = records.filter { it.kind == SipDiagKind.TRANSPORT }
        assertEquals(3, transport.size)
        assertEquals("opened", transport[0].fields.first { it.first == "state" }.second)
        assertEquals("suspect", transport[1].fields.first { it.first == "state" }.second)
        assertEquals("socket_error", transport[1].fields.first { it.first == "source" }.second)
        assertEquals("opened", transport[2].fields.first { it.first == "state" }.second)
    }

    @Test
    fun requestedAndGrantedExpiryAreBothVisible() {
        val acc = account(expiry = 120)
        diag.accountApplied("baresip", acc)
        diag.grantedExpiry(acc.id, 90)
        now = 2_000L
        diag.registrationChanged("baresip", acc.id, RegistrationState.REGISTERED, "200 OK")

        val applied = records.first()
        assertEquals("120", applied.fields.first { it.first == "req_exp_s" }.second)
        assertEquals("?", applied.fields.first { it.first == "granted_exp_s" }.second)
        val registration = records.last { it.kind == SipDiagKind.REGISTRATION }
        assertEquals("120", registration.fields.first { it.first == "req_exp_s" }.second)
        assertEquals("90", registration.fields.first { it.first == "granted_exp_s" }.second)
    }

    @Test
    fun refreshTriggersAreRecorded() {
        diag.refreshRequested("acc-uuid-1234", RefreshTrigger.NETWORK_CHANGE)
        diag.refreshRequested("acc-uuid-1234", RefreshTrigger.PUSH_WAKE)
        assertEquals(
            listOf("network_change", "push_wake"),
            records.map { it.fields.first().second },
        )
    }

    // ------------------------------------------------------------- lifecycle

    @Test
    fun removalAndShutdownNameWhoClosedTheTransport() {
        val a = account(id = "acc-a")
        val b = account(id = "acc-b")
        diag.accountApplied("baresip", a)
        diag.accountApplied("baresip", b)
        now = 2_000L
        diag.registrationChanged("baresip", a.id, RegistrationState.REGISTERED, "200 OK")
        diag.registrationChanged("baresip", b.id, RegistrationState.REGISTERED, "200 OK")

        now = 3_000L
        diag.accountRemoved(a.id)
        diag.engineShutdown("baresip")

        val closedTransports = records
            .filter { it.kind == SipDiagKind.TRANSPORT }
            .filter { r -> r.fields.any { it.first == "source" } }
        assertEquals("engine_policy", closedTransports.first().fields.first { it.first == "source" }.second)
        assertEquals("engine_lifetime", closedTransports.last().fields.first { it.first == "source" }.second)
    }

    @Test
    fun tunnelStateIsRecordedAppWide() {
        diag.tunnel(connected = false, detail = "tsnet stopped")
        val record = records.single()
        assertEquals(SipDiagKind.TUNNEL, record.kind)
        assertEquals("", record.accountRef)
        assertEquals(listOf("connected" to "false", "detail" to "tsnet stopped"), record.fields)
    }

    // ---------------------------------------------------------------- render

    @Test
    fun renderIsOneStableSanitizedLineWithoutSecrets() {
        val acc = account()
        diag.accountApplied("linphone", acc)
        val line = records.single().render()

        assertFalse(line.contains('\n'))
        assertFalse(line.contains('\r'))
        assertFalse(line.contains(acc.password))
        // Account reference is a short opaque prefix, never the full id.
        assertTrue(line.contains("acct=acc-uu"))
        assertFalse(line.contains(acc.id))
        assertTrue(line.startsWith("diag account acct=acc-uu at_ms=1000"))

        now = 2_000L
        diag.registrationChanged("linphone", acc.id, RegistrationState.ERROR, "line1\nline2\rline3")
        val detail = records.last { it.kind == SipDiagKind.REGISTRATION }
            .fields.first { it.first == "detail" }.second
        assertEquals("line1 line2 line3", detail)
    }
}
