package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1230 platform-funnel tests: a muted SIP call must stay muted when the SIM
 * call is answered OUTSIDE the app's Answer funnel (call key, headset/car
 * button, watch, another app through Telecom, auto-answer). Telecom's
 * answer-time mute(false) policy flip runs for every answerer
 * (CallAudioManager.onIncomingCallAnswered), and the #1207 answer-window guard
 * was armed only in the app's own answer path, so the platform flip's
 * true->false echo blessed the artefact re-deliveries and forward-unmuted the
 * muted SIP call (measured 0/3 outside the app funnel, issue #1230).
 *
 * Behavioural pins live on source regressions (same precedent as
 * SipMuteCellCooldown1178Test): the coordinator needs an Android runtime, so
 * the funnel's guard order and re-assert push, and the cellular listener's
 * answer detection, are pinned deterministically.
 */
class SipMuteReassert1230Test {

    private val coordinatorSource: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private val cellularSource: String = listOf(
        File("src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt"),
        File("app/src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt")
    ).first { it.exists() }.readText()

    private fun body(source: String, start: String, end: String): String {
        val from = source.indexOf(start)
        assertTrue("missing declaration: $start", from >= 0)
        val to = source.indexOf(end, from + start.length)
        assertTrue("missing end marker: $end", to > from)
        return source.substring(from, to)
    }

    private val funnel: String
        get() = body(
            coordinatorSource,
            "fun onSimCallAnsweredTransition() {",
            "\n    fun "
        )

    // ------------------------------------------------- platform funnel guard

    @Test
    fun funnel_armsAnswerWindowAndClearsMarker_forAnySimAnswer() {
        assertTrue("funnel clears stale genuine-unmute stamp", funnel.contains("telecomUnmuteOrigin = null"))
        assertTrue("funnel stamps the artefact event", funnel.contains("markTelecomMuteArtefactEvent()"))
        assertTrue("funnel arms the #1207 cooldown", funnel.contains("AnswerFlipCooldown.arm()"))
        val clearAt = funnel.indexOf("telecomUnmuteOrigin = null")
        val stampAt = funnel.indexOf("markTelecomMuteArtefactEvent()")
        val armAt = funnel.indexOf("AnswerFlipCooldown.arm()")
        assertTrue("clear present", clearAt >= 0)
        assertTrue("stamp present", stampAt >= 0)
        assertTrue("arm present", armAt >= 0)
        assertTrue("clear precedes stamp", clearAt < stampAt)
        assertTrue("stamp precedes arm", stampAt < armAt)
    }

    @Test
    fun funnel_reassertsUserMute_whenFlipBlessedRacedAhead() {
        // the platform flip's true->false echo may have blessed the per-leg
        // origin stamp before this transition callback: capture it before the
        // clear and re-assert the user's mute either way.
        val captureAt = funnel.indexOf("val origin = telecomUnmuteOrigin")
        val clearAt = funnel.indexOf("telecomUnmuteOrigin = null")
        assertTrue("flip blessing captured before clear", captureAt >= 0 && clearAt > captureAt)
        assertTrue(
            "re-assert push for muted call or raced flip blessing",
            funnel.contains("connection.setMuted(true)")
        )
        val pushAt = funnel.indexOf("connection.setMuted(true)")
        assertTrue("ended-phase guard precedes the re-assert push", funnel.indexOf("CallPhase.ENDED") < pushAt)
    }

    @Test
    fun funnel_skipsReassert_whenSipCallUnmutedAndNoFlip() {
        // user-unmuted SIP call before the answer: nothing to re-assert, no fight
        assertTrue(funnel.contains("primary.isMuted || flipBlessed"))
        assertTrue("ring-time snapshot remembered", funnel.contains("mutedAtSimRing"))
    }

    @Test
    fun funnel_doesNotFight_userUnmuteLongBeforeAnswer() {
        assertTrue(funnel.contains("userUnmutedLongBefore"))
        val pushAt = funnel.indexOf("connection.setMuted(true)")
        val excludeAt = funnel.indexOf("userUnmutedLongBefore")
        assertTrue("exclusion guards the re-assert push", excludeAt >= 0 && excludeAt < pushAt)
    }

    @Test
    fun ringSnapshot_seedsAtSimRingTime() {
        val wiring = coordinatorSource.substringAfter("onCellularIncomingWhileSipActive = {")
            .substringBefore("sipRings = {")
        assertTrue("ring-time snapshot of muted SIP primary", wiring.contains("simRingMutedSipCallIds"))
        assertTrue("snapshot only muted primary", wiring.contains("it.isMuted"))
    }

    @Test
    fun funnel_noSipCall_noOp() {
        val guard = funnel.substringBefore("telecomUnmuteOrigin = null")
        assertTrue("no SIP call returns before any guard churn", guard.contains("?: return"))
    }

    // ------------------------------------------- cellular listener detection

    @Test
    fun cellularListener_firesFunnel_onRingingToAnsweredTransition() {
        assertTrue(
            "onStateChanged detects the ringing->answered transition",
            cellularSource.contains("detectSimCallAnswered(")
        )
        assertTrue(
            "listener wired to the coordinator funnel",
            cellularSource.contains("onSimCallAnswered()")
        )
    }

    @Test
    fun cellularListener_firesFunnel_oncePerCall_onlyIncoming() {
        assertTrue(
            "once-per-call guard",
            cellularSource.contains("simCallAnswerFired.add(c)")
        )
        assertTrue(
            "incoming-only guard",
            cellularSource.contains("captureIsIncoming(c,")
        )
    }

    @Test
    fun cellularListener_addedAlreadyAnswered_incomingStillFires() {
        assertTrue(
            "call added already answered fires the funnel once",
            cellularSource.contains("in ANSWERED_STATES")
        )
    }
}
