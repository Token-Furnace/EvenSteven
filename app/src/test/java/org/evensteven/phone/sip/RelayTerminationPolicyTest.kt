package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Test

class RelayTerminationPolicyTest {

    @Test
    fun `non-required always forwards regardless of ice state or grace`() {
        val cases = listOf<String?>("RelayConnection", "HostConnection", "Failed", null)
        for (ice in cases) {
            assertEquals(
                "ice=$ice",
                RelayTerminationPolicy.Decision.Forward,
                RelayTerminationPolicy.decide(
                    relayRequired = false,
                    iceStateName = ice,
                    firstNonRelayAtMs = null,
                    nowMs = 10_000L,
                    graceMs = 3_000L,
                ),
            )
            assertEquals(
                "ice=$ice firstSeen",
                RelayTerminationPolicy.Decision.Forward,
                RelayTerminationPolicy.decide(
                    relayRequired = false,
                    iceStateName = ice,
                    firstNonRelayAtMs = 1_000L,
                    nowMs = 10_000L,
                    graceMs = 3_000L,
                ),
            )
        }
    }

    @Test
    fun `required relay connection forwards and signals grace clear`() {
        assertEquals(
            RelayTerminationPolicy.Decision.Forward,
            RelayTerminationPolicy.decide(
                relayRequired = true,
                iceStateName = "RelayConnection",
                firstNonRelayAtMs = null,
                nowMs = 5_000L,
                graceMs = 3_000L,
            ),
        )
        // Even if a stale first-seen exists, relay-established still forwards (caller clears it).
        assertEquals(
            RelayTerminationPolicy.Decision.Forward,
            RelayTerminationPolicy.decide(
                relayRequired = true,
                iceStateName = "RelayConnection",
                firstNonRelayAtMs = 1_000L,
                nowMs = 10_000L,
                graceMs = 3_000L,
            ),
        )
    }

    @Test
    fun `required non-relay with no first-seen starts grace`() {
        val nonRelayStates = listOf<String?>(
            "HostConnection",
            "ReflexiveConnection",
            "Failed",
            "NotActivated",
            "Running",
            "",
            "relayconnection", // case-sensitive: not the exact relay name
            null,
        )
        for (ice in nonRelayStates) {
            assertEquals(
                "ice=$ice",
                RelayTerminationPolicy.Decision.StartGrace,
                RelayTerminationPolicy.decide(
                    relayRequired = true,
                    iceStateName = ice,
                    firstNonRelayAtMs = null,
                    nowMs = 5_000L,
                    graceMs = 3_000L,
                ),
            )
        }
    }

    @Test
    fun `required non-relay within grace starts grace`() {
        assertEquals(
            RelayTerminationPolicy.Decision.StartGrace,
            RelayTerminationPolicy.decide(
                relayRequired = true,
                iceStateName = "HostConnection",
                firstNonRelayAtMs = 5_000L,
                nowMs = 7_999L, // 2999ms elapsed < 3000
                graceMs = 3_000L,
            ),
        )
        assertEquals(
            RelayTerminationPolicy.Decision.StartGrace,
            RelayTerminationPolicy.decide(
                relayRequired = true,
                iceStateName = null,
                firstNonRelayAtMs = 5_000L,
                nowMs = 5_000L, // 0ms elapsed
                graceMs = 3_000L,
            ),
        )
    }

    @Test
    fun `required non-relay at or past grace terminates`() {
        assertEquals(
            RelayTerminationPolicy.Decision.Terminate,
            RelayTerminationPolicy.decide(
                relayRequired = true,
                iceStateName = "HostConnection",
                firstNonRelayAtMs = 5_000L,
                nowMs = 8_000L, // exactly 3000ms
                graceMs = 3_000L,
            ),
        )
        assertEquals(
            RelayTerminationPolicy.Decision.Terminate,
            RelayTerminationPolicy.decide(
                relayRequired = true,
                iceStateName = "Failed",
                firstNonRelayAtMs = 5_000L,
                nowMs = 9_500L, // well past grace
                graceMs = 3_000L,
            ),
        )
        assertEquals(
            RelayTerminationPolicy.Decision.Terminate,
            RelayTerminationPolicy.decide(
                relayRequired = true,
                iceStateName = null,
                firstNonRelayAtMs = 0L,
                nowMs = 3_000L,
                graceMs = 3_000L,
            ),
        )
    }

    @Test
    fun `grace reset modeled as relay then non-relay restarts window`() {
        // Sustained non-relay would have terminated...
        assertEquals(
            RelayTerminationPolicy.Decision.Terminate,
            RelayTerminationPolicy.decide(
                relayRequired = true,
                iceStateName = "HostConnection",
                firstNonRelayAtMs = 1_000L,
                nowMs = 5_000L,
                graceMs = 3_000L,
            ),
        )
        // ...but a relay observation means FORWARD and caller clears first-seen.
        assertEquals(
            RelayTerminationPolicy.Decision.Forward,
            RelayTerminationPolicy.decide(
                relayRequired = true,
                iceStateName = "RelayConnection",
                firstNonRelayAtMs = 1_000L,
                nowMs = 5_000L,
                graceMs = 3_000L,
            ),
        )
        // After clear (null), a new non-relay observation starts grace again, not terminate.
        assertEquals(
            RelayTerminationPolicy.Decision.StartGrace,
            RelayTerminationPolicy.decide(
                relayRequired = true,
                iceStateName = "HostConnection",
                firstNonRelayAtMs = null,
                nowMs = 5_100L,
                graceMs = 3_000L,
            ),
        )
    }

    @Test
    fun `default grace is 3000ms`() {
        // Just under default grace -> start/continue grace.
        assertEquals(
            RelayTerminationPolicy.Decision.StartGrace,
            RelayTerminationPolicy.decide(
                relayRequired = true,
                iceStateName = "HostConnection",
                firstNonRelayAtMs = 1_000L,
                nowMs = 3_999L,
            ),
        )
        // At default grace -> terminate.
        assertEquals(
            RelayTerminationPolicy.Decision.Terminate,
            RelayTerminationPolicy.decide(
                relayRequired = true,
                iceStateName = "HostConnection",
                firstNonRelayAtMs = 1_000L,
                nowMs = 4_000L,
            ),
        )
    }

    @Test
    fun `matrix required x state x firstSeen x elapsed`() {
        val relayStates = listOf<String?>("RelayConnection")
        val nonRelayStates = listOf<String?>("HostConnection", "Failed", null)
        val firstSeenCases = listOf<Long?>(null, 1_000L)
        val nowCases = listOf(2_000L, 4_000L) // elapsed 1000 (<3000) and 3000 (>=3000) when firstSeen=1000

        for (ice in relayStates) {
            for (firstSeen in firstSeenCases) {
                for (now in nowCases) {
                    assertEquals(
                        "relay ice=$ice firstSeen=$firstSeen now=$now",
                        RelayTerminationPolicy.Decision.Forward,
                        RelayTerminationPolicy.decide(true, ice, firstSeen, now, 3_000L),
                    )
                }
            }
        }

        for (ice in nonRelayStates) {
            for (firstSeen in firstSeenCases) {
                for (now in nowCases) {
                    val expected = when {
                        firstSeen == null -> RelayTerminationPolicy.Decision.StartGrace
                        now - firstSeen >= 3_000L -> RelayTerminationPolicy.Decision.Terminate
                        else -> RelayTerminationPolicy.Decision.StartGrace
                    }
                    assertEquals(
                        "non-relay ice=$ice firstSeen=$firstSeen now=$now",
                        expected,
                        RelayTerminationPolicy.decide(true, ice, firstSeen, now, 3_000L),
                    )
                }
            }
        }
    }
}
