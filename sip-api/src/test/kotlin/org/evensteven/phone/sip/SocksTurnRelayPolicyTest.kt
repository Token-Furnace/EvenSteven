package org.evensteven.phone.sip

import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.SignalingProxyType
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.TurnRelayTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SocksTurnRelayPolicyTest {

    private fun socksTurnAccount(
        id: String = "acc-st-1",
        transport: SipTransport = SipTransport.TLS,
        proxyType: SignalingProxyType = SignalingProxyType.SOCKS5,
        proxyHost: String = "socks.example",
        proxyPort: Int? = 443,
        proxyUser: String = "socks-user",
        proxyTls: Boolean = true,
        policy: MediaRelayPolicy = MediaRelayPolicy.RELAY_ONLY,
        turnHost: String = "turn.example",
        turnPort: Int? = 443,
        turnUser: String = "turn-user",
        turnPass: String = "TURN_SECRET_SENTINEL",
        turnRealm: String = "turn.example",
        turnTransport: TurnRelayTransport = TurnRelayTransport.TLS,
    ) = SipAccount(
        id = id,
        displayName = "SOCKS+TURN",
        username = "alice",
        password = "sip-password",
        domain = "registrar.example",
        port = 5061,
        transport = transport,
        mediaEncryption = SipMediaEncryption.SRTP,
        mediaEncryptionMandatory = true,
        signalingProxyType = proxyType,
        signalingProxyHost = proxyHost,
        signalingProxyPort = proxyPort,
        signalingProxyUsername = proxyUser,
        signalingProxyPassword = "PROXY_SECRET_SENTINEL",
        signalingProxyAuthRequired = proxyUser.isNotEmpty(),
        signalingProxyTls = proxyTls,
        mediaRelayPolicy = policy,
        turnRelayHost = turnHost,
        turnRelayPort = turnPort,
        turnRelayUsername = turnUser,
        turnRelayPassword = turnPass,
        turnRelayRealm = turnRealm,
        turnRelayTransport = turnTransport,
    )

    @Test
    fun validSocksTurnAdmitsWithoutNativeTurnCapability() {
        val acc = socksTurnAccount()
        val route = SignalingRoute.resolve(acc) as SignalingRoute.Spec
        var socksCalls = 0
        var socksTurnCalls = 0

        for (nativeCap in listOf(false, true)) {
            val result = SocksTurnRelayPolicy.admit(
                account = acc,
                route = route,
                nativeTurnRelayCapable = nativeCap,
                socksRelayProvider = { socksCalls++; 5001 },
                socksTurnRelayProvider = { socksTurnCalls++; 5123 },
            )
            val admitted = result as SocksTurnRelayPolicy.Admission.SocksTurnPlugin
            assertEquals(5123, admitted.loopbackPort)
            assertEquals("turn.example", admitted.turn.hostBare)
            assertEquals(443, admitted.turn.port)
            assertEquals(TurnRelayTransport.TLS, admitted.turn.transport)
            assertEquals(true, admitted.route.proxy?.tls)
        }
        assertEquals(0, socksCalls)
        assertEquals(2, socksTurnCalls)
    }

    @Test
    fun tlsCertDateProviderCodesMapToDateRefusal() {
        // Issue #625 Go leg: bridge setup codes -2/-3 map to the
        // dedicated TLS_CERT_DATE refusal with cause, in BOTH plugin
        // branches; -1 stays generic unavailability (unchanged).
        val signalingOnly = socksTurnAccount(policy = MediaRelayPolicy.OFF)
        val signalingRoute = SignalingRoute.resolve(signalingOnly) as SignalingRoute.Spec
        val expiredSignaling = SocksTurnRelayPolicy.admit(
            account = signalingOnly,
            route = signalingRoute,
            nativeTurnRelayCapable = false,
            socksRelayProvider = { SocksTurnRelayPolicy.SETUP_TLS_CERT_EXPIRED },
            socksTurnRelayProvider = { 5123 },
        )
        assertEquals(
            SocksTurnRelayPolicy.Admission.Refused(
                kind = SocksTurnRelayPolicy.RefusalKind.TLS_CERT_DATE,
                fields = setOf("signalingProxyType"),
                certDateCause = CertDateCause.EXPIRED,
            ),
            expiredSignaling,
        )

        val turnAcc = socksTurnAccount()
        val turnRoute = SignalingRoute.resolve(turnAcc) as SignalingRoute.Spec
        val notYetValidTurn = SocksTurnRelayPolicy.admit(
            account = turnAcc,
            route = turnRoute,
            nativeTurnRelayCapable = false,
            socksRelayProvider = { 5001 },
            socksTurnRelayProvider = { SocksTurnRelayPolicy.SETUP_TLS_CERT_NOT_YET_VALID },
        )
        assertEquals(
            SocksTurnRelayPolicy.Admission.Refused(
                kind = SocksTurnRelayPolicy.RefusalKind.TLS_CERT_DATE,
                fields = setOf("signalingProxyType"),
                certDateCause = CertDateCause.NOT_YET_VALID,
            ),
            notYetValidTurn,
        )

        val generic = SocksTurnRelayPolicy.admit(
            account = signalingOnly,
            route = signalingRoute,
            nativeTurnRelayCapable = false,
            socksRelayProvider = { -1 },
            socksTurnRelayProvider = { 5123 },
        )
        assertEquals(
            SocksTurnRelayPolicy.Admission.Refused(
                kind = SocksTurnRelayPolicy.RefusalKind.SOCKS_UNAVAILABLE,
                fields = setOf("signalingProxyType"),
            ),
            generic,
        )
    }

    @Test
    fun tlsCertTrustProviderCodeMapsToTrustRefusal() {
        // Issue #1116 Go leg: bridge setup code -4 maps to the dedicated
        // TLS_CERT_UNTRUSTED refusal without a date cause, in BOTH plugin
        // branches, checked before the generic refusal; -1 stays generic.
        val signalingOnly = socksTurnAccount(policy = MediaRelayPolicy.OFF)
        val signalingRoute = SignalingRoute.resolve(signalingOnly) as SignalingRoute.Spec
        val untrustedSignaling = SocksTurnRelayPolicy.admit(
            account = signalingOnly,
            route = signalingRoute,
            nativeTurnRelayCapable = false,
            socksRelayProvider = { SocksTurnRelayPolicy.SETUP_TLS_CERT_UNTRUSTED },
            socksTurnRelayProvider = { 5123 },
        )
        assertEquals(
            SocksTurnRelayPolicy.Admission.Refused(
                kind = SocksTurnRelayPolicy.RefusalKind.TLS_CERT_UNTRUSTED,
                fields = setOf("signalingProxyType"),
            ),
            untrustedSignaling,
        )

        val turnAcc = socksTurnAccount()
        val turnRoute = SignalingRoute.resolve(turnAcc) as SignalingRoute.Spec
        val untrustedTurn = SocksTurnRelayPolicy.admit(
            account = turnAcc,
            route = turnRoute,
            nativeTurnRelayCapable = false,
            socksRelayProvider = { 5001 },
            socksTurnRelayProvider = { SocksTurnRelayPolicy.SETUP_TLS_CERT_UNTRUSTED },
        )
        assertEquals(
            SocksTurnRelayPolicy.Admission.Refused(
                kind = SocksTurnRelayPolicy.RefusalKind.TLS_CERT_UNTRUSTED,
                fields = setOf("signalingProxyType"),
            ),
            untrustedTurn,
        )
    }

    @Test
    fun invalidOrBlankTurnRefusesBeforeCallingAnyProvider() {
        for ((acc, expectedFields) in listOf(
            socksTurnAccount(turnHost = "") to setOf("turnRelayHost"),
            socksTurnAccount(turnHost = "bad host!") to setOf("turnRelayHost"),
            socksTurnAccount(turnPort = 0) to setOf("turnRelayPort"),
            socksTurnAccount(turnHost = "turn.example:3478", turnPort = 443) to
                setOf("turnRelayHost", "turnRelayPort"),
        )) {
            val route = SignalingRoute.resolve(acc) as SignalingRoute.Spec
            var providerCalls = 0
            val result = SocksTurnRelayPolicy.admit(
                account = acc,
                route = route,
                nativeTurnRelayCapable = false,
                socksRelayProvider = { providerCalls++; 5001 },
                socksTurnRelayProvider = { providerCalls++; 5123 },
            )
            val refused = result as SocksTurnRelayPolicy.Admission.Refused
            assertEquals(SocksTurnRelayPolicy.RefusalKind.TURN_INVALID, refused.kind)
            assertEquals(expectedFields, refused.fields)
            assertEquals(0, providerCalls)
        }
    }

    @Test
    fun missingSocksTurnPluginProviderRefusesFailClosed() {
        val acc = socksTurnAccount()
        val route = SignalingRoute.resolve(acc) as SignalingRoute.Spec
        for (badPort in listOf(null, 0, -1)) {
            val result = SocksTurnRelayPolicy.admit(
                account = acc,
                route = route,
                nativeTurnRelayCapable = false,
                socksRelayProvider = { 5001 },
                socksTurnRelayProvider = { badPort },
            )
            val refused = result as SocksTurnRelayPolicy.Admission.Refused
            assertEquals(SocksTurnRelayPolicy.RefusalKind.SOCKS_TURN_UNAVAILABLE, refused.kind)
            assertEquals(setOf("signalingProxyType", "mediaRelayPolicy"), refused.fields)
        }
    }

    @Test
    fun nonTlsSocksTurnRefusesBeforeConsultingProvider() {
        for (transport in listOf(SipTransport.UDP, SipTransport.TCP)) {
            val acc = socksTurnAccount(transport = transport)
            val route = SignalingRoute.resolve(acc) as SignalingRoute.Spec
            var providerCalls = 0
            val result = SocksTurnRelayPolicy.admit(
                account = acc,
                route = route,
                nativeTurnRelayCapable = false,
                socksRelayProvider = { providerCalls++; 5001 },
                socksTurnRelayProvider = { providerCalls++; 5123 },
            )
            val refused = result as SocksTurnRelayPolicy.Admission.Refused
            assertEquals(SocksTurnRelayPolicy.RefusalKind.SOCKS_NON_TLS, refused.kind)
            assertEquals(setOf("signalingProxyType", "transport"), refused.fields)
            assertEquals(0, providerCalls)
        }
    }

    @Test
    fun relayOnlyWithoutSocks5ContinuesRefusingFailClosed() {
        val acc = socksTurnAccount(proxyType = SignalingProxyType.NONE)
        val route = SignalingRoute.resolve(acc) as SignalingRoute.Spec
        var providerCalls = 0

        val refused = SocksTurnRelayPolicy.admit(
            account = acc,
            route = route,
            nativeTurnRelayCapable = false,
            socksRelayProvider = { providerCalls++; 5001 },
            socksTurnRelayProvider = { providerCalls++; 5123 },
        ) as SocksTurnRelayPolicy.Admission.Refused
        assertEquals(SocksTurnRelayPolicy.RefusalKind.MEDIA_RELAY_UNAVAILABLE, refused.kind)
        assertEquals(setOf("mediaRelayPolicy"), refused.fields)
        assertEquals(0, providerCalls)

        val nativeTurn = SocksTurnRelayPolicy.admit(
            account = acc,
            route = route,
            nativeTurnRelayCapable = true,
            socksRelayProvider = { providerCalls++; 5001 },
            socksTurnRelayProvider = { providerCalls++; 5123 },
        ) as SocksTurnRelayPolicy.Admission.NativeTurnRelay
        assertEquals("turn.example", nativeTurn.turn.hostBare)
        assertEquals(0, providerCalls)
    }

    @Test
    fun socks5WithoutRelayOnlyUsesSignalingOnlyProvider() {
        for (policy in listOf(MediaRelayPolicy.OFF, MediaRelayPolicy.RELAY_PREFERRED)) {
            val acc = socksTurnAccount(policy = policy, turnHost = "")
            val route = SignalingRoute.resolve(acc) as SignalingRoute.Spec
            var turnProviderCalls = 0
            val admitted = SocksTurnRelayPolicy.admit(
                account = acc,
                route = route,
                nativeTurnRelayCapable = false,
                socksRelayProvider = { 5099 },
                socksTurnRelayProvider = { turnProviderCalls++; 5123 },
            ) as SocksTurnRelayPolicy.Admission.SocksSignalingOnly
            assertEquals(5099, admitted.loopbackPort)
            assertEquals(0, turnProviderCalls)
        }
    }

    @Test
    fun natModeAlwaysDisablesStunAndIceForSocksTurnPluginAccounts() {
        for (isTailnet in listOf(false, true)) {
            for (isLocal in listOf(false, true)) {
                assertEquals(
                    SocksTurnRelayPolicy.MediaNatMode.PLUGIN_RELAY_NO_STUN_ICE,
                    SocksTurnRelayPolicy.natMode(
                        viaSocksTurn = true,
                        isTailnet = isTailnet,
                        isLocalAddress = isLocal,
                    ),
                )
            }
        }
        assertEquals(
            SocksTurnRelayPolicy.MediaNatMode.DIRECT_WITH_STUN,
            SocksTurnRelayPolicy.natMode(viaSocksTurn = false, isTailnet = false, isLocalAddress = false),
        )
        assertEquals(
            SocksTurnRelayPolicy.MediaNatMode.LOCAL_OR_TAILNET_DIRECT,
            SocksTurnRelayPolicy.natMode(viaSocksTurn = false, isTailnet = true, isLocalAddress = false),
        )
        assertEquals(
            SocksTurnRelayPolicy.MediaNatMode.LOCAL_OR_TAILNET_DIRECT,
            SocksTurnRelayPolicy.natMode(viaSocksTurn = false, isTailnet = false, isLocalAddress = true),
        )
    }

    @Test
    fun canonicalRelayKeyMatchesGoBridgeFormatAndIsolation() {
        val acc = socksTurnAccount(id = "acc-a", proxyUser = "alice")
        val route = SignalingRoute.resolve(acc) as SignalingRoute.Spec
        val turn = (MediaRelayGuard.resolveTurn(acc) as MediaRelayGuard.TurnResult.Spec).turn

        // SHA-256("alice") = 2bd806c97f0e00af1a1fc3328fa763a9269723c8db8fac4f93af71db186d6e90
        assertEquals("2bd806c9", SocksTurnRelayPolicy.userTag("alice"))
        assertEquals("anon", SocksTurnRelayPolicy.userTag(""))

        val key = SocksTurnRelayPolicy.canonicalRelayKey(route, turn)
        assertEquals(
            "socksturn:socks.example:443:true:2bd806c9->registrar.example:5061/turn:turn.example:443:TLS",
            key,
        )
        assertFalse("key must not carry raw username", key.contains("alice"))
        assertFalse("key must not carry passwords", key.contains("SECRET"))

        assertTrue(SocksTurnRelayPolicy.matchesRelayKey(key, "acc-a", route, turn))
        assertTrue(SocksTurnRelayPolicy.matchesRelayKey("acc-a", "acc-a", route, turn))
        assertTrue(SocksTurnRelayPolicy.matchesRelayKey("", "acc-a", route, turn))
        assertFalse(SocksTurnRelayPolicy.matchesRelayKey("acc-b", "acc-a", route, turn))
        assertFalse(
            SocksTurnRelayPolicy.matchesRelayKey(
                "socksturn:other.example:443:true:2bd806c9->registrar.example:5061/turn:turn.example:443:TLS",
                "acc-a",
                route,
                turn,
            ),
        )
        assertFalse(
            SocksTurnRelayPolicy.matchesRelayKey(
                "socksturn:socks.example:443:true:2bd806c9->registrar.example:5061/turn:other-turn.example:443:TLS",
                "acc-a",
                route,
                turn,
            ),
        )
    }

    @Test
    fun pluginPathsLeaveCallEncryptionToTheUser() {
        // Issue #50: only "Require encryption" refuses plaintext. The path
        // (SOCKS5 alone or SOCKS5+TURN) admits every encryption setting.
        SipMediaEncryption.entries.forEach { encryption ->
            listOf(MediaRelayPolicy.OFF, MediaRelayPolicy.RELAY_ONLY).forEach { relay ->
                val acc = socksTurnAccount(policy = relay)
                    .copy(mediaEncryption = encryption, mediaEncryptionMandatory = false)
                val admission = SocksTurnRelayPolicy.admit(
                    account = acc,
                    route = SignalingRoute.resolve(acc) as SignalingRoute.Spec,
                    nativeTurnRelayCapable = false,
                    socksRelayProvider = { 5123 },
                    socksTurnRelayProvider = { 5124 },
                )
                if (relay == MediaRelayPolicy.RELAY_ONLY) {
                    assertTrue("$encryption", admission is SocksTurnRelayPolicy.Admission.SocksTurnPlugin)
                } else {
                    assertEquals(
                        "$encryption",
                        SocksTurnRelayPolicy.Admission.SocksSignalingOnly(5123),
                        admission,
                    )
                }
            }
        }
    }
}
