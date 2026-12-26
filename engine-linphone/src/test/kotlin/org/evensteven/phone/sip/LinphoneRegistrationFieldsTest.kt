package org.evensteven.phone.sip

import org.evensteven.phone.model.SignalingProxyType
import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.TurnRelayTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LinphoneRegistrationFieldsTest {
    private val account = SipAccount(
        displayName = "Test", username = "alice", authUsername = "a",
        password = "b|c", domain = "example.org"
    )

    private fun SipAccount.fields() = linphoneRegistrationFields(null, "")

    @Test fun changingFieldBoundariesRequiresRegistration() {
        assertNotEquals(account.fields(), account.copy(authUsername = "a|b", password = "c").fields())
        assertNotEquals(
            account.copy(authUsername = "a|", password = "").fields(),
            account.copy(password = "|").fields()
        )
        assertNotEquals(
            account.copy(password = "b", domain = "c|example.org").fields(),
            account.fields()
        )
    }

    @Test fun equivalentConfigurationCanKeepRegistration() {
        assertEquals(account.fields(), account.copy(username = "alice@example.org", authUsername = " a ").fields())
    }

    @Test fun routingAndMediaPolicyChangesRequireRegistration() {
        assertNotEquals(account.fields(), account.linphoneRegistrationFields(5061, ""))
        assertNotEquals(account.fields(), account.linphoneRegistrationFields(null, "pn-param=test"))
        assertNotEquals(account.fields(), account.copy(mediaEncryptionMandatory = true).fields())
    }

    @Test fun callerIdNameChangesRequireRegistration() {
        // Issue #516: callerIdName feeds the From display name; a name-only edit
        // must rebuild the account identity.
        assertNotEquals(account.fields(), account.copy(callerIdName = "Bugs Bunny").fields())
        assertNotEquals(
            account.copy(callerIdName = "Alice").fields(),
            account.copy(callerIdName = "Bob").fields(),
        )
    }

    @Test fun equivalentCallerIdNameSpellingsCompareEqual() {
        // Sanitized-equivalence: whitespace/non-ASCII-only differences that normalize
        // to the same value must not churn registration.
        assertEquals(account.fields(), account.copy(callerIdName = "  ").fields())
        assertEquals(
            account.copy(callerIdName = "Bugs").fields(),
            account.copy(callerIdName = "  Bugs  ").fields(),
        )
        // Non-ASCII stripped by sanitizer -> same as empty.
        assertEquals(account.fields(), account.copy(callerIdName = "🐰").fields())
    }

    @Test fun callerIdNameRegistrationValueIsTheCappedFromName() {
        // Issue #516: the value compared here is exactly the From display name
        // (15-char cap, no quote/backslash), so an over-long stored name must
        // compare equal to its capped form and never churn registration.
        assertEquals(
            account.copy(callerIdName = "Bugs Bunny 1234").fields(),
            account.copy(callerIdName = "Bugs Bunny 123456789012").fields(),
        )
        assertEquals(
            account.copy(callerIdName = "Bugs").fields(),
            account.copy(callerIdName = "Bu\"gs\\").fields(),
        )
        // Header-breaking / non-ASCII forms normalize like their ASCII result.
        assertEquals(
            account.copy(callerIdName = "aB").fields(),
            account.copy(callerIdName = "a\r\nB").fields(),
        )
        assertEquals(account.fields(), account.copy(callerIdName = "١٢٣").fields())
        // The exact capped value is what the engine hands to the identity.
        assertTrue(
            account.copy(callerIdName = "Bugs Bunny 123456789012")
                .linphoneRegistrationFields(null, "").contains("Bugs Bunny 1234"),
        )
    }

    @Test fun mediaRelayPolicyChangesRequireRegistration() {
        assertNotEquals(
            account.fields(),
            account.copy(mediaRelayPolicy = MediaRelayPolicy.RELAY_PREFERRED).fields(),
        )
        assertNotEquals(
            account.fields(),
            account.copy(mediaRelayPolicy = MediaRelayPolicy.RELAY_ONLY).fields(),
        )
        assertNotEquals(
            account.copy(mediaRelayPolicy = MediaRelayPolicy.RELAY_PREFERRED).fields(),
            account.copy(mediaRelayPolicy = MediaRelayPolicy.RELAY_ONLY).fields(),
        )
    }

    @Test fun signalingProxyChangesRequireRegistration() {
        val withProxy = account.copy(
            signalingProxyType = SignalingProxyType.SOCKS5,
            signalingProxyHost = "socks.example",
            signalingProxyPort = 1080,
            signalingProxyUsername = "socks-user",
            signalingProxyPassword = "proxy-secret",
            signalingProxyAuthRequired = true,
        )
        assertNotEquals(account.fields(), withProxy.fields())
        assertNotEquals(
            withProxy.fields(),
            withProxy.copy(signalingProxyPassword = "rotated-secret").fields(),
        )
        assertNotEquals(
            withProxy.fields(),
            withProxy.copy(signalingProxyHost = "other-socks.example").fields(),
        )
        assertNotEquals(
            withProxy.fields(),
            withProxy.copy(signalingProxyPort = 1081).fields(),
        )
        assertNotEquals(
            withProxy.fields(),
            withProxy.copy(signalingProxyUsername = "other-user").fields(),
        )
        assertNotEquals(
            withProxy.fields(),
            withProxy.copy(signalingProxyAuthRequired = false).fields(),
        )
        assertNotEquals(
            withProxy.fields(),
            withProxy.copy(signalingProxyPort = null).fields(),
        )
        assertNotEquals(
            withProxy.fields(),
            withProxy.copy(signalingProxyTls = true).fields(),
        )
    }

    @Test fun turnRelayEndpointChangesRequireRegistration() {
        val withTurn = account.copy(
            mediaRelayPolicy = MediaRelayPolicy.RELAY_ONLY,
            turnRelayHost = "turn.example", turnRelayPort = 3478,
            turnRelayUsername = "turn-user", turnRelayPassword = "turn-secret",
            turnRelayRealm = "turn-realm",
        )
        assertNotEquals(account.fields(), withTurn.fields())
        assertNotEquals(withTurn.fields(), withTurn.copy(turnRelayPassword = "rotated").fields())
        assertNotEquals(withTurn.fields(), withTurn.copy(turnRelayHost = "other.example").fields())
        assertNotEquals(withTurn.fields(), withTurn.copy(turnRelayPort = null).fields())
        assertNotEquals(
            withTurn.fields(),
            withTurn.copy(turnRelayTransport = TurnRelayTransport.TCP).fields(),
        )
    }

    @Test fun equivalentRouteSpellingsCompareEqualAndRealChangesDiffer() {
        // Issue #51: fields come from the resolved descriptor, so scheme /
        // embedded-port spellings of the same route keep the registration,
        // while an actual host or port change forces a new one.
        val base = account.copy(domain = "example.org", port = 5060)
        assertEquals(
            base.fields(),
            base.copy(domain = "sip:example.org").fields(),
        )
        assertEquals(
            base.fields(),
            base.copy(domain = "example.org:5060").fields(),
        )
        assertNotEquals(base.fields(), base.copy(domain = "example.org:5061", port = 5061).fields())
        assertNotEquals(base.fields(), base.copy(domain = "other.example.org", port = 5060).fields())
        // Proxy spelled with its embedded port vs bare + field port: same route.
        val viaProxyEmbedded = base.copy(outboundProxy = "proxy.example:5090", port = 5090)
        val viaProxyBare = base.copy(outboundProxy = "proxy.example", port = 5090)
        assertEquals(viaProxyEmbedded.fields(), viaProxyBare.fields())
        assertNotEquals(viaProxyEmbedded.fields(), viaProxyBare.copy(port = 5091).fields())
    }

    @Test fun identityUriUsesDescriptorHostStrippingSchemePortAndBracketingIpv6() {
        // Issue #51: addAccount builds the identity from the descriptor, so a
        // stored domain with scheme/port or a bracketed IPv6 literal cannot
        // leak into the identity URI (and auth realm uses identityHost).
        fun identityOf(acc: SipAccount): String {
            val spec = SignalingRoute.resolve(
                SignalingRouteInput(domain = acc.domain, port = acc.port, transport = acc.transport)
            ) as SignalingRoute.Spec
            assertEquals(spec.identityHostBracketed.removeSurrounding("[", "]"), spec.identityHost)
            return linphoneIdentityUri(acc.cleanUser, spec)
        }
        assertEquals("sip:alice@example.org", identityOf(account))
        assertEquals(
            "sip:alice@example.org",
            identityOf(account.copy(domain = "sip:example.org:5060", port = 5060)),
        )
        assertEquals(
            "sip:alice@[2001:db8::1]",
            identityOf(account.copy(domain = "[2001:db8::1]:5061", port = 5061)),
        )
        // Outbound proxy changes the route, never the identity.
        assertEquals(
            "sip:alice@example.org",
            identityOf(account.copy(outboundProxy = "proxy.example:5090", port = 5090)),
        )
    }

    // ccpump #875 defects 1-2: verdict toString and registration fields
    // must never carry raw credential material.
    @Test fun admittedToStringNeverRendersCredentialSentinels() {
        val spec = SignalingRoute.Spec(
            identityHost = "registrar.example",
            identityHostBracketed = "registrar.example",
            routeHostBare = "registrar.example",
            routeHostBracketed = "registrar.example",
            routePort = 5061,
            transport = SipTransport.TLS,
            tlsServerName = "registrar.example",
            requiresRelay = true,
            proxy = SignalingProxySpec(
                type = SignalingProxyType.SOCKS5,
                hostBare = "proxy.example",
                port = 1080,
                username = "proxy-user-sentinel",
                authRequired = true,
                tls = true,
            ),
        )
        val admitted = LinphoneAccountGate.Admitted(
            routeSpec = spec,
            effectiveAccount = account,
            socksLoopbackPort = 61001,
            viaSocksTurn = true,
            socksTurnRoute = spec,
            socksTurnTurn = MediaRelayGuard.TurnRelaySpec(
                hostBare = "turn.example",
                port = 443,
                username = "turn-user-sentinel",
                realm = "turn-realm-sentinel",
            ),
            socksTurnLoopbackPort = 61002,
            relayPort = 61003,
            relayToken = "relay-token-sentinel",
            contactParams = "xev=relay-token-sentinel",
            registrationFields = listOf("x"),
        )
        val rendered = admitted.toString()
        assertFalse(rendered, rendered.contains("proxy-user-sentinel"))
        assertFalse(rendered, rendered.contains("turn-user-sentinel"))
        assertFalse(rendered, rendered.contains("turn-realm-sentinel"))
        assertFalse(rendered, rendered.contains("relay-token-sentinel"))
    }

    @Test fun registrationFieldsFingerprintRelayToken() {
        val withToken = account.linphoneRegistrationFields(null, "pn-param=t;xev=relay-token-sentinel")
        val joined = withToken.joinToString("|")
        assertFalse(joined, joined.contains("relay-token-sentinel"))
        assertTrue(joined.contains("pn-param=t"))
        assertEquals(
            withToken,
            account.linphoneRegistrationFields(null, "pn-param=t;xev=relay-token-sentinel"),
        )
        assertNotEquals(
            withToken,
            account.linphoneRegistrationFields(null, "pn-param=t;xev=other-token"),
        )
    }
}
