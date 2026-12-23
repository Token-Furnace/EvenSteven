package org.evensteven.phone.sip

import org.evensteven.phone.model.RegistrationState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #755: pure transport-liveness policy shared by both engines above the
 * port. Tables pin the keepalive schedule, the dead-transport verdict inputs,
 * the re-register trigger (immediate first, then the historical ladder) and
 * the honest-state mapping (registered-but-dead must never read Online).
 */
class TransportLivenessPolicyTest {

    // ------------------------------------------------------------- schedule

    @Test
    fun keepaliveIntervalIsWellUnderExpiry() {
        // 120s is the PBX registration expiry (issue #755) and the Linphone
        // clamp ceiling (LinphoneEngine params.expires coerceIn(60, 120)).
        assertTrue(
            TransportLivenessPolicy.KEEPALIVE_INTERVAL_MS < TransportLivenessPolicy.REGISTRATION_EXPIRY_MS,
        )
        assertTrue(
            TransportLivenessPolicy.DEAD_AFTER_MS < TransportLivenessPolicy.REGISTRATION_EXPIRY_MS,
        )
        // Pinned values: 30s probe interval, dead after two missed windows.
        assertEquals(30_000L, TransportLivenessPolicy.KEEPALIVE_INTERVAL_MS)
        assertEquals(60_000L, TransportLivenessPolicy.DEAD_AFTER_MS)
        assertEquals(120_000L, TransportLivenessPolicy.REGISTRATION_EXPIRY_MS)
        // #866: an unanswered probe is a failure only after SIP Timer F
        // (64*T1 = 32 s, RFC 3261 section 17.1.2.2) has surely passed.
        assertEquals(35_000L, TransportLivenessPolicy.PROBE_TIMEOUT_MS)
        assertTrue(TransportLivenessPolicy.PROBE_TIMEOUT_MS > 32_000L)
        assertTrue(TransportLivenessPolicy.PROBE_TIMEOUT_MS < TransportLivenessPolicy.REGISTRATION_EXPIRY_MS)
    }

    @Test
    fun keepaliveDueAtIntervalBoundary() {
        val t0 = 1_000_000L
        assertFalse(TransportLivenessPolicy.keepaliveDue(t0, t0 + 29_999L))
        assertTrue(TransportLivenessPolicy.keepaliveDue(t0, t0 + 30_000L))
        assertTrue(TransportLivenessPolicy.keepaliveDue(t0, t0 + 90_000L))
    }

    @Test
    fun unknownOrZeroTimestampIsDueImmediately() {
        // Fail-safe: an unknown (0/negative) last-traffic timestamp never
        // skips the probe; callers gate on established accounts themselves.
        assertTrue(TransportLivenessPolicy.keepaliveDue(0L, 0L))
        assertTrue(TransportLivenessPolicy.keepaliveDue(0L, Long.MAX_VALUE / 2))
        assertTrue(TransportLivenessPolicy.keepaliveDue(-5L, 10L))
    }

    @Test
    fun customIntervalHonored() {
        val t0 = 500L
        assertFalse(TransportLivenessPolicy.keepaliveDue(t0, t0 + 9_999L, intervalMs = 10_000L))
        assertTrue(TransportLivenessPolicy.keepaliveDue(t0, t0 + 10_000L, intervalMs = 10_000L))
        // Degenerate interval never fires.
        assertFalse(TransportLivenessPolicy.keepaliveDue(t0, t0 + 999_999L, intervalMs = 0L))
    }

    // ---------------------------------------------------------- dead verdict

    @Test
    fun anyExplicitFailureIsDeadEvenWithFreshTraffic() {
        val t0 = 1_000_000L
        for (failure in TransportLivenessPolicy.TransportFailure.entries) {
            assertEquals(
                "failure $failure must force DEAD",
                TransportLivenessPolicy.Liveness.DEAD,
                TransportLivenessPolicy.liveness(t0, t0 + 1_000L, failure),
            )
        }
    }

    @Test
    fun staleTrafficIsDeadAtBoundary() {
        val t0 = 1_000_000L
        assertEquals(
            TransportLivenessPolicy.Liveness.ALIVE,
            TransportLivenessPolicy.liveness(t0, t0 + 59_999L),
        )
        assertEquals(
            TransportLivenessPolicy.Liveness.DEAD,
            TransportLivenessPolicy.liveness(t0, t0 + 60_000L),
        )
        assertEquals(
            TransportLivenessPolicy.Liveness.DEAD,
            TransportLivenessPolicy.liveness(t0, t0 + 45L * 60L * 1000L),
        )
    }

    @Test
    fun unknownTrafficIsNeitherAliveNorDead() {
        // Never-registered (timestamp zero/unknown): no claim either way.
        assertEquals(TransportLivenessPolicy.Liveness.UNKNOWN, TransportLivenessPolicy.liveness(0L, 0L))
        assertEquals(
            TransportLivenessPolicy.Liveness.UNKNOWN,
            TransportLivenessPolicy.liveness(0L, Long.MAX_VALUE / 2),
        )
        assertEquals(
            TransportLivenessPolicy.Liveness.UNKNOWN,
            TransportLivenessPolicy.liveness(-1L, 10L),
        )
    }

    @Test
    fun freshTrafficIsAlive() {
        val t0 = 1_000_000L
        assertEquals(TransportLivenessPolicy.Liveness.ALIVE, TransportLivenessPolicy.liveness(t0, t0))
        assertEquals(TransportLivenessPolicy.Liveness.ALIVE, TransportLivenessPolicy.liveness(t0, t0 + 1_000L))
    }

    // ------------------------------------------------- re-register trigger

    @Test
    fun firstReregisterIsImmediate() {
        assertEquals(0L, TransportLivenessPolicy.reregisterDelayMs(0))
        assertEquals(0L, TransportLivenessPolicy.reregisterDelayMs(1))
        assertEquals(0L, TransportLivenessPolicy.reregisterDelayMs(-3))
    }

    @Test
    fun backoffComposesWithHistoricalLadderAndCaps() {
        // Historical Linphone recovery ladder 3/6/12/20/30s, now shared:
        // attempt 2 onward walks it, capped at the last element.
        assertEquals(3_000L, TransportLivenessPolicy.reregisterDelayMs(2))
        assertEquals(6_000L, TransportLivenessPolicy.reregisterDelayMs(3))
        assertEquals(12_000L, TransportLivenessPolicy.reregisterDelayMs(4))
        assertEquals(20_000L, TransportLivenessPolicy.reregisterDelayMs(5))
        assertEquals(30_000L, TransportLivenessPolicy.reregisterDelayMs(6))
        assertEquals(30_000L, TransportLivenessPolicy.reregisterDelayMs(1_000))
    }

    @Test
    fun jitterOnlySpreadsCappedAttempts() {
        // Historical ladder untouched...
        assertEquals(30_000L, TransportLivenessPolicy.reregisterDelayMs(6, jitterMs = 5_000L))
        // ...capped attempts add the clamped spread.
        assertEquals(35_000L, TransportLivenessPolicy.reregisterDelayMs(7, jitterMs = 5_000L))
        assertEquals(35_000L, TransportLivenessPolicy.reregisterDelayMs(1_000, jitterMs = 99_999L))
        assertEquals(30_000L, TransportLivenessPolicy.reregisterDelayMs(7))
    }

    @Test
    fun fastAttemptsCoverTheWholeLadderPlusTheImmediateFirstTry() {
        // Attempts 1..N are 0s then every ladder rung; the last rung is the
        // permanent cap for every later attempt.
        assertEquals(
            TransportLivenessPolicy.REREGISTER_BACKOFF_MS.size + 1,
            TransportLivenessPolicy.REREGISTER_FAST_ATTEMPTS,
        )
        assertEquals(
            TransportLivenessPolicy.REREGISTER_BACKOFF_MS.last(),
            TransportLivenessPolicy.reregisterDelayMs(TransportLivenessPolicy.REREGISTER_FAST_ATTEMPTS),
        )
    }

    @Test
    fun backoffTableMatchesHistoricalRecoveryValues() {
        // One source for both engines: the table IS the historical
        // LinphoneEngine RECOVERY_BACKOFF_MS ladder (#755 consolidation).
        assertEquals(
            listOf(3_000L, 6_000L, 12_000L, 20_000L, 30_000L),
            TransportLivenessPolicy.REREGISTER_BACKOFF_MS.toList(),
        )
    }

    // --------------------------------------------------- honest-state map

    @Test
    fun registeredButDeadIsNotOnline() {
        assertEquals(
            RegistrationState.ERROR,
            TransportLivenessPolicy.honestRegistrationState(
                RegistrationState.REGISTERED,
                TransportLivenessPolicy.Liveness.DEAD,
            ),
        )
    }

    @Test
    fun registeredAliveOrUnknownStaysRegistered() {
        for (liveness in listOf(TransportLivenessPolicy.Liveness.ALIVE, TransportLivenessPolicy.Liveness.UNKNOWN)) {
            assertEquals(
                RegistrationState.REGISTERED,
                TransportLivenessPolicy.honestRegistrationState(RegistrationState.REGISTERED, liveness),
            )
        }
    }

    @Test
    fun otherStatesPassThroughUnchanged() {
        for (state in listOf(
            RegistrationState.UNREGISTERED,
            RegistrationState.REGISTERING,
            RegistrationState.ERROR,
        )) {
            for (liveness in TransportLivenessPolicy.Liveness.entries) {
                assertEquals(state, TransportLivenessPolicy.honestRegistrationState(state, liveness))
            }
        }
    }

    // ------------------------------------------- dead-episode hold (E1)

    @Test
    fun deadEpisodeHoldsHonestErrorOverNonEstablishingStates() {
        // Checker E1: refresh/progress evidence during a reported dead
        // episode must not overwrite the honest ERROR (no Online flap).
        for (state in listOf(RegistrationState.REGISTERED, RegistrationState.REGISTERING)) {
            assertTrue(
                "dead episode must hold honest ERROR over $state",
                TransportLivenessPolicy.deadEpisodeHoldsHonestError(
                    deadReported = true,
                    state = state,
                ),
            )
        }
    }

    @Test
    fun deadEpisodeHoldPassesThroughEstablishedAndTerminalStates() {
        for (state in listOf(RegistrationState.ERROR, RegistrationState.UNREGISTERED)) {
            assertFalse(
                "already-honest $state passes through untouched",
                TransportLivenessPolicy.deadEpisodeHoldsHonestError(
                    deadReported = true,
                    state = state,
                ),
            )
        }
        for (state in RegistrationState.entries) {
            assertFalse(
                "no dead episode reported: $state never held",
                TransportLivenessPolicy.deadEpisodeHoldsHonestError(
                    deadReported = false,
                    state = state,
                ),
            )
        }
    }
}
