package org.evensteven.phone.sip

import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.TurnRelayTransport
import org.evensteven.phone.sip.MediaRelayGuard.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaRelayGuardTest {

    private val iceStates: List<String?> = listOf(
        "RelayConnection",
        "HostConnection",
        "ReflexiveConnection",
        "Failed",
        "InProgress",
        "NotActivated",
        "unknown",
        "",
        "relayconnection",
        " RelayConnection",
        null,
    )

    @Test fun requiredRelayTruthTable() {
        assertFalse(MediaRelayGuard.requiredRelay(MediaRelayPolicy.OFF))
        // Advisory only today: PREFERRED does not require a relay.
        assertFalse(MediaRelayGuard.requiredRelay(MediaRelayPolicy.RELAY_PREFERRED))
        assertTrue(MediaRelayGuard.requiredRelay(MediaRelayPolicy.RELAY_ONLY))
    }

    @Test fun offForwardsAnyIceState() {
        for (iceState in iceStates) {
            assertEquals(
                "OFF/$iceState",
                Decision.Forward,
                MediaRelayGuard.decide(
                    MediaRelayGuard.requiredRelay(MediaRelayPolicy.OFF), iceState,
                ),
            )
        }
    }

    @Test fun preferredForwardsDirectToday() {
        // Until a TURN surface exists, PREFERRED behaves exactly as OFF.
        for (iceState in iceStates) {
            assertEquals(
                "PREFERRED/$iceState",
                Decision.Forward,
                MediaRelayGuard.decide(
                    MediaRelayGuard.requiredRelay(MediaRelayPolicy.RELAY_PREFERRED), iceState,
                ),
            )
        }
    }

    @Test fun relayOnlyForwardsOnlyOnRelayConnection() {
        val required = MediaRelayGuard.requiredRelay(MediaRelayPolicy.RELAY_ONLY)
        assertEquals(
            Decision.Forward,
            MediaRelayGuard.decide(required, "RelayConnection"),
        )
        for (iceState in iceStates - "RelayConnection") {
            assertEquals(
                "RELAY_ONLY/$iceState",
                Decision.Terminate,
                MediaRelayGuard.decide(required, iceState),
            )
        }
    }

    // ------------------------------------------------ TURN endpoint (issue #53)

    private fun turnSpec(input: MediaRelayGuard.TurnRelayInput): MediaRelayGuard.TurnRelaySpec =
        (MediaRelayGuard.resolveTurn(input) as MediaRelayGuard.TurnResult.Spec).turn

    private fun turnRefused(input: MediaRelayGuard.TurnRelayInput): Set<String> =
        (MediaRelayGuard.resolveTurn(input) as MediaRelayGuard.TurnResult.Refused).fields

    @Test fun turnEndpointDefaultsToPort3478AndCarriesNoPassword() {
        val spec = turnSpec(
            MediaRelayGuard.TurnRelayInput(
                host = "turn.example", username = "turn-user", realm = "turn-realm",
            )
        )
        assertEquals("turn.example", spec.hostBare)
        assertEquals(3478, spec.port)
        assertEquals("turn-user", spec.username)
        assertEquals("turn-realm", spec.realm)
        assertEquals(TurnRelayTransport.TLS, spec.transport)
        assertFalse(spec.hostIsIpv6Literal)
    }

    @Test fun turnEndpointPropagatesTransportAndRedactsPasswordFromAccount() {
        for (transport in TurnRelayTransport.entries) {
            val acc = SipAccount(
                displayName = "Turn",
                username = "alice",
                password = "sip-password",
                domain = "registrar.example",
                mediaRelayPolicy = MediaRelayPolicy.RELAY_ONLY,
                turnRelayHost = "turn.example",
                turnRelayPort = 443,
                turnRelayUsername = "turn-user",
                turnRelayPassword = "TURN_SECRET_NEVER_IN_SPEC",
                turnRelayRealm = "turn-realm",
                turnRelayTransport = transport,
            )
            val resolved = MediaRelayGuard.resolveTurn(acc) as MediaRelayGuard.TurnResult.Spec
            assertEquals("turn.example", resolved.turn.hostBare)
            assertEquals(443, resolved.turn.port)
            assertEquals("turn-user", resolved.turn.username)
            assertEquals("turn-realm", resolved.turn.realm)
            assertEquals(transport, resolved.turn.transport)
            assertFalse(resolved.turn.toString().contains("TURN_SECRET_NEVER_IN_SPEC"))
        }
    }

    @Test fun turnEndpointPortPrecedenceAndBracketedIpv6() {
        assertEquals(
            3479,
            turnSpec(MediaRelayGuard.TurnRelayInput(host = "turn.example:3479")).port,
        )
        assertEquals(
            3480,
            turnSpec(MediaRelayGuard.TurnRelayInput(host = "turn.example:3480", port = 3480)).port,
        )
        val ipv6 = turnSpec(MediaRelayGuard.TurnRelayInput(host = "[2001:db8::3]:3478", port = 3478))
        assertEquals("2001:db8::3", ipv6.hostBare)
        assertTrue(ipv6.hostIsIpv6Literal)
        // Scheme-prefixed stored host strips like the signaling parser.
        assertEquals(
            "turn.example",
            turnSpec(MediaRelayGuard.TurnRelayInput(host = "sip:turn.example", port = 3478)).hostBare,
        )
    }

    @Test fun turnEndpointRefusalsNameTurnFieldsOnly() {
        assertEquals(
            setOf("turnRelayHost"),
            turnRefused(MediaRelayGuard.TurnRelayInput(host = "")),
        )
        assertEquals(
            setOf("turnRelayHost"),
            turnRefused(MediaRelayGuard.TurnRelayInput(host = "not a host!")),
        )
        assertEquals(
            setOf("turnRelayHost"),
            turnRefused(MediaRelayGuard.TurnRelayInput(host = "turn.example;transport=udp")),
        )
        assertEquals(
            setOf("turnRelayPort"),
            turnRefused(MediaRelayGuard.TurnRelayInput(host = "turn.example", port = 0)),
        )
        assertEquals(
            setOf("turnRelayHost", "turnRelayPort"),
            turnRefused(MediaRelayGuard.TurnRelayInput(host = "turn.example:3479", port = 3480)),
        )
    }

    @Test fun decideWithoutRequirementNeverTerminates() {
        for (iceState in iceStates) {
            assertEquals(
                Decision.Forward,
                MediaRelayGuard.decide(false, iceState),
            )
        }
    }
}
