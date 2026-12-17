package org.evensteven.phone.sip

import org.evensteven.phone.model.MediaRelayPolicy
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

    @Test fun decideWithoutRequirementNeverTerminates() {
        for (iceState in iceStates) {
            assertEquals(
                Decision.Forward,
                MediaRelayGuard.decide(false, iceState),
            )
        }
    }
}
