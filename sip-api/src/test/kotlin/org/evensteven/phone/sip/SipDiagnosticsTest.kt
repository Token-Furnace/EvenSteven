package org.evensteven.phone.sip

import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SignalingProxyType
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
        proxy: SignalingProxyType = SignalingProxyType.NONE,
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
        signalingProxyType = proxy,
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
        assertEquals("socks-plugin", routeClassOf(account(proxy = SignalingProxyType.SOCKS5)))
        // SOCKS5 wins when both switches are on: both engines route signaling
        // via the SOCKS plugin loopback first (ccpump defect 5, PR #758).
        assertEquals(
            "socks-plugin",
            routeClassOf(account(tailscale = true, proxy = SignalingProxyType.SOCKS5)),
        )
    }

    @Test
    fun registrationMarkerMarksEveryCallbackNotOnlySuccesses() {
        // Marker contract: REGISTRATION = last callback of ANY state;
        // SIGNALING_SUCCESS/TRANSPORT_ESTABLISHED stay success-only, so a run
        // of failed re-registrations discriminates instead of looking idle
        // (ccpump defect 4, PR #758).
        diag.accountApplied("linphone", account())
        now = 2_000L
        diag.registrationChanged(
            "linphone", "acc-uuid-1234", RegistrationState.ERROR, "503 Service Unavailable",
        )
        now = 3_000L
        diag.mark(SipDiagMarker.NETWORK_TRANSITION)

        val fields = records.last { it.kind == SipDiagKind.CLOCK }.fields.toMap()
        assertEquals("1000", fields["registration_age_ms"])
        assertFalse(fields.containsKey("signaling_success_age_ms"))
        assertFalse(fields.containsKey("transport_established_age_ms"))
    }

    @Test
    fun concurrentMarksAndRecordsDoNotCorruptState() {
        // One recorder is fed from main, connectivity-callback and engine
        // threads in production (ccpump defect 2, PR #758). Smoke pin: heavy
        // concurrent marking/recording completes and the clock stays usable.
        // Local instance + synchronized sink: the class fixture list is not
        // thread-safe and must not be the thing under test.
        val recs = java.util.Collections.synchronizedList(mutableListOf<SipDiagRecord>())
        val local = SipDiagnostics(nowMs = { now }, emit = { recs += it })
        val threads = (1..8).map { t ->
            Thread {
                repeat(500) { i ->
                    local.mark(SipDiagMarker.entries[(t + i) % SipDiagMarker.entries.size])
                    local.registrationChanged(
                        "eng$t", "acc-uuid-1234", RegistrationState.ERROR, "503",
                        atMs = (i * 10).toLong(),
                    )
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(10_000); check(!it.isAlive) }

        local.mark(SipDiagMarker.USER_INTERACTION)
        val fields = synchronized(recs) { recs.last { it.kind == SipDiagKind.CLOCK } }.fields.toMap()
        assertTrue(fields.containsKey("user_interaction_age_ms"))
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
        diag.registrationChanged("baresip", id, RegistrationState.REGISTERED, "200 OK", answered = true)

        now = 109_000L
        diag.registrationChanged("baresip", id, RegistrationState.REGISTERED, "200 OK", answered = true)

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
        diag.registrationChanged("baresip", id, RegistrationState.REGISTERED, "200 OK", answered = true)
        now = 2_000L
        diag.registrationChanged("baresip", id, RegistrationState.ERROR, "110 Connection timed out")
        // Same verdict again: no duplicate transport record.
        now = 3_000L
        diag.registrationChanged("baresip", id, RegistrationState.ERROR, "110 Connection timed out")
        now = 4_000L
        diag.registrationChanged("baresip", id, RegistrationState.REGISTERED, "200 OK", answered = true)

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
        diag.registrationChanged("baresip", acc.id, RegistrationState.REGISTERED, "200 OK", answered = true)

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
        diag.registrationChanged("baresip", a.id, RegistrationState.REGISTERED, "200 OK", answered = true)
        diag.registrationChanged("baresip", b.id, RegistrationState.REGISTERED, "200 OK", answered = true)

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
