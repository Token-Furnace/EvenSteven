package org.evensteven.phone.sip

import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.sip.baresip.BaresipSipEngine
import org.evensteven.phone.sip.baresip.BaresipNativePort
import org.evensteven.phone.sip.baresip.FakeBaresipPort
import org.evensteven.phone.sip.baresip.RecordingVoipListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #51 criterion 3 regression remainder: table-driven adapter test across BOTH
 * SIP engines for the six route rows (IPv4, IPv6, hostname, explicit port,
 * required relay unavailable, incompatible engine).
 *
 * Linphone rows execute on the JVM through the extracted pure gate
 * [linphoneAccountGate] (no liblinphone Core runs on host tests, so the
 * adapter rows were source-pinned before); Baresip rows run through
 * [BaresipSipEngine] + [FakeBaresipPort] inside the same table. Every row
 * asserts both engines refuse before any native registration when they
 * refuse, and that no stored host/secret value reaches status details or
 * logs.
 */
class Issue51CrossEngineAdapterTableTest {

    private data class Row(
        val name: String,
        val account: SipAccount,
        val linphoneRefused: Pair<RegistrationState, String>? = null,
        val linphoneLog: String? = null,
        val checkLinphoneAdmitted: ((SignalingRoute.Spec) -> Unit)? = null,
        val baresipAdmitted: Boolean = true,
        val checkBaresipNative: ((BaresipNativePort.Account) -> Unit)? = null,
        val baresipRefusedDetailContains: List<String> = emptyList(),
    )

    private fun account(
        domain: String = "example.com",
        port: Int = 5061,
        transport: SipTransport = SipTransport.TLS,
        mandatory: Boolean = true,
        media: SipMediaEncryption = SipMediaEncryption.SRTP,
    ) = SipAccount(
        id = "acc-row",
        displayName = "Alice",
        username = "alice",
        password = "ROW_SECRET",
        domain = domain,
        port = port,
        transport = transport,
        mediaEncryption = media,
        mediaEncryptionMandatory = mandatory,
    )

    private fun runBaresip(acc: SipAccount): Triple<FakeBaresipPort, RecordingVoipListener, BaresipSipEngine> {
        val port = FakeBaresipPort()
        val listener = RecordingVoipListener()
        val engine = BaresipSipEngine(port, listener)
        engine.syncAccounts(listOf(acc))
        return Triple(port, listener, engine)
    }

    @Test
    fun crossEngineAdapterTableCoversSixRouteRows() {
        val rows = listOf(
            Row(
                name = "ipv4",
                account = account(domain = "192.0.2.10"),
                checkLinphoneAdmitted = { spec ->
                    assertEquals("192.0.2.10", spec.identityHostBracketed)
                    assertEquals("192.0.2.10", spec.routeHostBare)
                    assertEquals(5061, spec.routePort)
                    assertEquals("192.0.2.10", spec.tlsServerName)
                    assertNull(spec.proxy)
                },
                checkBaresipNative = { native ->
                    assertEquals("sip:alice@192.0.2.10", native.uri)
                    assertEquals("192.0.2.10", native.routeHostBare)
                    assertEquals(5061, native.routePort)
                    assertEquals("192.0.2.10", native.tlsServerName)
                },
            ),
            Row(
                name = "ipv6",
                account = account(domain = "[2001:db8::1]:5061", port = 5061),
                linphoneRefused = RegistrationState.ERROR to "Invalid SIP address",
                linphoneLog = "account route refused: IPv6 route literal unsupported by this engine",
                baresipAdmitted = true,
                checkBaresipNative = { native ->
                    assertEquals("sip:alice@[2001:db8::1]", native.uri)
                    assertEquals("2001:db8::1", native.routeHostBare)
                    assertEquals(5061, native.routePort)
                    assertEquals("2001:db8::1", native.tlsServerName)
                },
            ),
            Row(
                name = "hostname",
                account = account(domain = "example.com"),
                checkLinphoneAdmitted = { spec ->
                    assertEquals("example.com", spec.identityHostBracketed)
                    assertEquals("example.com", spec.routeHostBare)
                    assertEquals(5061, spec.routePort)
                },
                checkBaresipNative = { native ->
                    assertEquals("sip:alice@example.com", native.uri)
                    assertEquals("example.com", native.routeHostBare)
                    assertEquals(5061, native.routePort)
                },
            ),
            Row(
                name = "explicit-port",
                account = account(domain = "sip.example.com", port = 5061),
                checkLinphoneAdmitted = { spec ->
                    assertEquals("sip.example.com", spec.routeHostBare)
                    assertEquals(5061, spec.routePort)
                    assertEquals("sip.example.com", spec.tlsServerName)
                },
                checkBaresipNative = { native ->
                    assertEquals("sip:alice@sip.example.com", native.uri)
                    assertEquals("sip.example.com", native.routeHostBare)
                    assertEquals(5061, native.routePort)
                    assertEquals(5061, native.port)
                },
            ),
            Row(
                name = "required-relay-unavailable",
                account = account(domain = "relay.example.com").copy(useEmbeddedTailscale = true),
                linphoneRefused = RegistrationState.UNREGISTERED to "Built-in Tailscale offline",
                linphoneLog = null,
                baresipAdmitted = false,
                baresipRefusedDetailContains = listOf("useEmbeddedTailscale"),
            ),
            Row(
                name = "incompatible-engine",
                account = account(domain = "relay-only.example.com").copy(
                    mediaRelayPolicy = MediaRelayPolicy.RELAY_ONLY,
                    turnRelayHost = "turn.example",
                    turnRelayPort = 3478,
                ),
                linphoneRefused = RegistrationState.ERROR to "relay-only media unavailable",
                linphoneLog = "account media relay refused: fields=mediaRelayPolicy mode=RELAY_ONLY",
                baresipAdmitted = false,
                baresipRefusedDetailContains = listOf("cannot restrict media to relay", "mediaRelayPolicy"),
            ),
            Row(
                name = "ipv6-outbound-proxy",
                // #51 remainder: engine-level pin that an IPv6 outbound proxy
                // keeps identity hostname, bare route host, embedded port,
                // bare TLS server name and the raw bracketed proxy string.
                account = account(domain = "identity.example").copy(outboundProxy = "[2001:db8::2]:5061"),
                linphoneRefused = RegistrationState.ERROR to "Invalid SIP address",
                linphoneLog = "account route refused: IPv6 route literal unsupported by this engine",
                baresipAdmitted = true,
                checkBaresipNative = { native ->
                    assertEquals("sip:alice@identity.example", native.uri)
                    assertEquals("2001:db8::2", native.routeHostBare)
                    assertEquals(5061, native.routePort)
                    assertEquals(5061, native.port)
                    assertEquals("2001:db8::2", native.tlsServerName)
                    assertEquals("[2001:db8::2]:5061", native.outboundProxy)
                },
            ),
        )

        for (row in rows) {
            val acc = row.account
            val route = SignalingRoute.resolve(acc.toSignalingRouteInput())
            var admissionCalls = 0
            var embeddedRelayCalls = 0
            val verdict = linphoneAccountGate(
                acc = acc,
                route = route,
                admission = {
                    admissionCalls++
                    val spec = route as SignalingRoute.Spec
                    SocksTurnRelayPolicy.admit(
                        account = acc,
                        route = spec,
                        nativeTurnRelayCapable = false,
                        socksRelayProvider = { null },
                        socksTurnRelayProvider = { null },
                    )
                },
                pushContactParamsProvider = { null },
                embeddedTailscaleRelayProvider = { embeddedRelayCalls++; null },
                relayTokenProvider = null,
            )
            when (verdict) {
                is LinphoneAccountGate.Refused -> {
                    assertNotNull("${row.name}: expected refusal", row.linphoneRefused)
                    val refused = row.linphoneRefused!!
                    assertEquals("${row.name}: state", refused.first, verdict.state)
                    assertEquals("${row.name}: detail", refused.second, verdict.detail)
                    if (row.linphoneLog == null) {
                        assertNull("${row.name}: log", verdict.log)
                    } else {
                        assertEquals("${row.name}: log", row.linphoneLog, verdict.log)
                    }
                    assertFalse(
                        "${row.name}: refusal leaks stored host values",
                        verdict.detail.contains("relay.example") ||
                            verdict.detail.contains("relay-only.example") ||
                            verdict.detail.contains("turn.example") ||
                            (verdict.log ?: "").contains("ROW_SECRET")
                    )
                }
                is LinphoneAccountGate.Admitted -> {
                    assertNull("${row.name}: unexpected refusal", row.linphoneRefused)
                    val spec = verdict.routeSpec
                    row.checkLinphoneAdmitted?.invoke(spec)
                    assertEquals("${row.name}: relay port", null, verdict.relayPort)
                    assertTrue("${row.name}: fields", verdict.registrationFields.isNotEmpty())
                    assertEquals("${row.name}: effective account", acc, verdict.effectiveAccount)
                }
            }
            if (row.name == "ipv6" || row.name == "ipv6-outbound-proxy") {
                assertEquals("${row.name}: gate before relay providers", 0, admissionCalls)
            } else {
                assertTrue("${row.name}: admission consulted", admissionCalls >= 1)
            }
            if (row.name == "required-relay-unavailable") {
                assertEquals(1, embeddedRelayCalls)
            } else {
                assertEquals(0, embeddedRelayCalls)
            }

            val (port, listener, _) = runBaresip(acc)
            if (row.baresipAdmitted) {
                assertEquals("${row.name}: baresip admitted", 1, port.added.size)
                val native = port.added.single()
                row.checkBaresipNative?.invoke(native)
                assertEquals(
                    "${row.name}: baresip registration state",
                    RegistrationState.REGISTERING,
                    listener.registrations.last().state,
                )
            } else {
                assertEquals("${row.name}: baresip refused before port", 0, port.added.size)
                assertTrue("${row.name}: baresip registered empty", port.registered.isEmpty())
                val status = listener.registrations.last()
                assertEquals(RegistrationState.ERROR, status.state)
                row.baresipRefusedDetailContains.forEach { token ->
                    assertTrue("${row.name}: detail contains $token", status.detail.contains(token))
                }
                assertFalse(
                    "${row.name}: baresip detail leaks host values",
                    status.detail.contains("relay.example") ||
                        status.detail.contains("relay-only.example") ||
                        status.detail.contains("turn.example")
                )
            }
            assertFalse(
                "${row.name}: logs leak secrets",
                listener.logs.any { it.contains("ROW_SECRET") }
            )
        }
    }

    @Test
    fun linphoneTlsCertDateRefusalNamesDateCauseWithoutLeaking() {
        // Issue #625 Go leg (Linphone side): a TLS_CERT_DATE admission
        // refusal renders the classifier-recognized date detail and
        // never defaults/falls back to another engine or account.
        val acc = account(domain = "registrar.example.com")
        val route = SignalingRoute.resolve(acc.toSignalingRouteInput())
        val verdict = linphoneAccountGate(
            acc = acc,
            route = route,
            admission = {
                SocksTurnRelayPolicy.Admission.Refused(
                    kind = SocksTurnRelayPolicy.RefusalKind.TLS_CERT_DATE,
                    fields = setOf("signalingProxyType"),
                    certDateCause = CertDateCause.EXPIRED,
                )
            },
            pushContactParamsProvider = { null },
            embeddedTailscaleRelayProvider = { null },
            relayTokenProvider = null,
        )
        val refused = verdict as LinphoneAccountGate.Refused
        assertEquals(RegistrationState.ERROR, refused.state)
        assertTrue(refused.detail.contains("Signaling proxy unavailable"))
        assertTrue(refused.detail.contains("certificate has expired"))
        assertTrue((refused.log ?: "").contains("certDate=EXPIRED"))
        assertFalse(refused.detail.contains("ROW_SECRET"))
        assertFalse((refused.log ?: "").contains("ROW_SECRET"))
    }

    @Test
    fun linphoneTailnetTlsCertDateRefusalNamesDateCauseWithoutLeaking() {
        // Issue #598: certificate-date failure on the embedded-Tailscale
        // TLS leg (provider returns the -2/-3 setup codes) renders the
        // same dedicated clock-skew refusal as the plugin legs — never
        // the generic "Built-in Tailscale offline" detail, never a
        // usable port, never a fallback route.
        val acc = account(domain = "relay.example.com").copy(useEmbeddedTailscale = true)
        val route = SignalingRoute.resolve(acc.toSignalingRouteInput())
        val cases = listOf(
            Triple(
                SocksTurnRelayPolicy.SETUP_TLS_CERT_EXPIRED,
                CertDateCause.EXPIRED,
                "certificate has expired",
            ),
            Triple(
                SocksTurnRelayPolicy.SETUP_TLS_CERT_NOT_YET_VALID,
                CertDateCause.NOT_YET_VALID,
                "certificate is not yet valid",
            ),
        )
        for ((code, cause, suffix) in cases) {
            val verdict = linphoneAccountGate(
                acc = acc,
                route = route,
                admission = { SocksTurnRelayPolicy.Admission.Standard },
                pushContactParamsProvider = { null },
                embeddedTailscaleRelayProvider = { code },
                relayTokenProvider = null,
            )
            val refused = verdict as LinphoneAccountGate.Refused
            assertEquals(RegistrationState.ERROR, refused.state)
            assertTrue(refused.detail.contains("Signaling proxy unavailable"))
            assertTrue(refused.detail.contains(suffix))
            assertFalse(refused.detail.contains("Built-in Tailscale offline"))
            assertTrue((refused.log ?: "").contains("certDate=$cause"))
            assertFalse(refused.detail.contains("ROW_SECRET"))
            assertFalse((refused.log ?: "").contains("ROW_SECRET"))
        }
    }

    @Test
    fun linphoneTailnetTlsCertTrustRefusalPlainWordsWithoutLeaking() {
        // Issue #1116: certificate-not-trusted on the embedded-Tailscale
        // TLS leg (provider returns the -4 setup code) renders the
        // plain-words refusal — never the generic "Built-in Tailscale
        // offline" detail, never a usable port, never a fallback route.
        val acc = account(domain = "relay.example.com").copy(useEmbeddedTailscale = true)
        val route = SignalingRoute.resolve(acc.toSignalingRouteInput())
        val verdict = linphoneAccountGate(
            acc = acc,
            route = route,
            admission = { SocksTurnRelayPolicy.Admission.Standard },
            pushContactParamsProvider = { null },
            embeddedTailscaleRelayProvider = { SocksTurnRelayPolicy.SETUP_TLS_CERT_UNTRUSTED },
            relayTokenProvider = null,
        )
        val refused = verdict as LinphoneAccountGate.Refused
        assertEquals(RegistrationState.ERROR, refused.state)
        assertTrue(refused.detail.contains("Server certificate not trusted"))
        assertFalse(refused.detail.contains("Built-in Tailscale offline"))
        assertTrue((refused.log ?: "").contains("certTrust=untrusted"))
        assertFalse(refused.detail.contains("ROW_SECRET"))
        assertFalse((refused.log ?: "").contains("ROW_SECRET"))
    }
}
