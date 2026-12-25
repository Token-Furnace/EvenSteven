package org.evensteven.phone.service

import org.evensteven.phone.service.SipCallTransitions.MuteReassertAction.LOCAL_APPLY
import org.evensteven.phone.service.SipCallTransitions.MuteReassertAction.NONE
import org.evensteven.phone.service.SipCallTransitions.MuteReassertAction.TELECOM_PUSH
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1230 D1/D2 per-leg re-assert decision tables: the pure seam
 * [SipCallTransitions.decideMuteReassert] maps (legIsPrimary, armed,
 * userUnmutedLongBefore, simCallActive) to {NONE, LOCAL_APPLY,
 * TELECOM_PUSH}. While a SIM call is answered/active the push (service-wide
 * through the bound InCallService) must never be chosen — it would mute the
 * answered SIM leg (#1230 D1); the re-assert stays local for the primary leg
 * and per-leg NONE for a secondary-armed leg (engine-global local apply covers
 * its mic; its slot copy follows front toggles via applySipMute's sync,
 * #1230 D2). Genuine-unmute preservation rows: the leg's own
 * userUnmutedLongBefore exclusion wins over every arm.
 */
class SipMutePerLeg1230Test {

    private fun decide(
        legIsPrimary: Boolean,
        armed: Boolean,
        userUnmutedLongBefore: Boolean,
        simCallActive: Boolean
    ) = SipCallTransitions.decideMuteReassert(
        legIsPrimary = legIsPrimary,
        armed = armed,
        userUnmutedLongBefore = userUnmutedLongBefore,
        simCallActive = simCallActive
    )

    // ------------------------------------------------- D1: never push while SIM answered/active

    @Test
    fun simActive_armed_neverTelecomPush_forAnyLeg() {
        val rows = listOf(
            true to LOCAL_APPLY,   // primary leg, gate closed -> local re-assert
            false to NONE          // secondary leg, gate closed -> no per-leg push
        )
        rows.forEach { (legIsPrimary, expected) ->
            assertEquals(
                "SIM-active armed leg must never choose TELECOM_PUSH",
                expected, decide(legIsPrimary, armed = true, userUnmutedLongBefore = false, simCallActive = true)
            )
        }
        assertTrue(
            "SIM-active armed rows never TELECOM_PUSH",
            listOf(true, false).none {
                decide(it, armed = true, userUnmutedLongBefore = false, simCallActive = true) == TELECOM_PUSH
            }
        )
    }

    @Test
    fun simActive_unarmed_none() {
        assertEquals(NONE, decide(true, armed = false, userUnmutedLongBefore = false, simCallActive = true))
        assertEquals(NONE, decide(false, armed = false, userUnmutedLongBefore = false, simCallActive = true))
    }

    @Test
    fun simActive_excluded_genuineUnmuteWins_none() {
        assertEquals(NONE, decide(true, armed = true, userUnmutedLongBefore = true, simCallActive = true))
        assertEquals(NONE, decide(false, armed = true, userUnmutedLongBefore = true, simCallActive = true))
    }

    // ------------------------------------------- gate open: push seam restored per leg

    @Test
    fun noSimCall_armed_pushRestored() {
        assertEquals(TELECOM_PUSH, decide(true, armed = true, userUnmutedLongBefore = false, simCallActive = false))
        assertEquals(TELECOM_PUSH, decide(false, armed = true, userUnmutedLongBefore = false, simCallActive = false))
    }

    @Test
    fun noSimCall_excluded_none() {
        assertEquals(NONE, decide(true, armed = true, userUnmutedLongBefore = true, simCallActive = false))
        assertEquals(NONE, decide(false, armed = true, userUnmutedLongBefore = true, simCallActive = false))
    }

    @Test
    fun noSimCall_unarmed_none() {
        assertEquals(NONE, decide(true, armed = false, userUnmutedLongBefore = false, simCallActive = false))
    }

    // ----------------------------------- D2 stale-secondary scenario (seam inputs)

    /**
     * Front unmuted after promotion, secondary snapshot-armed: with the
     * applySipMute slot sync (#1230 D2) the secondary copy follows front
     * toggles, so the stale isMuted arm is gone; the snapshot arm may still
     * fire, and the per-leg exclusion must consult the secondary leg's own
     * (sync-updated) unmute stamp entry:
     *  - stamp fresh inside the answer window (racing unmute, #1207 fail-safe)
     *    -> exclusion false, armed true: never TELECOM_PUSH while SIM active.
     *  - stamp older than the window (genuine unmute long before) -> exclusion
     *    true -> NONE: the lifted mute wins, no re-assert.
     */
    @Test
    fun staleSecondary_snapshotArmed_simActive_neverPush() {
        assertEquals(NONE, decide(false, armed = true, userUnmutedLongBefore = false, simCallActive = true))
        assertEquals(NONE, decide(false, armed = true, userUnmutedLongBefore = true, simCallActive = true))
    }

    @Test
    fun staleSecondary_snapshotArmed_gateOpen_pushRestoredUntilExcluded() {
        assertEquals(TELECOM_PUSH, decide(false, armed = true, userUnmutedLongBefore = false, simCallActive = false))
        assertEquals(NONE, decide(false, armed = true, userUnmutedLongBefore = true, simCallActive = false))
    }

    // ---------------------------------------------- genuine-unmute preservation rows

    @Test
    fun genuineUnmuteLongBefore_winsOverEveryArm() {
        listOf(true, false).forEach { primary ->
            listOf(true, false).forEach { simActive ->
                assertEquals(
                    "genuine unmute long before wins: primary=$primary simActive=$simActive",
                    NONE,
                    decide(primary, armed = true, userUnmutedLongBefore = true, simActive)
                )
            }
        }
    }

    @Test
    fun racingUnmuteInsideWindow_failSafeReassert() {
        // inside the window the exclusion is false: the re-assert fires
        // (local while SIM active, push once the gate reopens) per #1207.
        assertEquals(LOCAL_APPLY, decide(true, armed = true, userUnmutedLongBefore = false, simCallActive = true))
        assertEquals(TELECOM_PUSH, decide(true, armed = true, userUnmutedLongBefore = false, simCallActive = false))
    }
}