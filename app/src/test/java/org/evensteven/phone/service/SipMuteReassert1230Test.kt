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
    fun funnel_optionB_noServiceWideRepush() {
        // rc-actions rejected option C (service-wide re-push mutes the answered
        // SIM leg + session-latch side effects): the restored re-assert push is
        // scoped to the primary SIP connection only, null-safe, guarded by the
        // arms below; no service-wide push-all representation remains.
        assertFalse("funnel must not service-wide re-push", funnel.contains("connection.setMuted(true)"))
        assertTrue(
            "restored re-assert push scoped to primary connection, null-safe",
            funnel.contains("sipConnections[leg.callId]?.setMuted(true)")
        )
        assertTrue(
            "existing suppressed re-push seam unchanged in handler",
            coordinatorSource.contains("connection?.setMuted(true)")
        )
    }

    @Test
    fun funnel_endedGuard_precedesGuardChurn() {
        val endedAt = funnel.indexOf("CallPhase.ENDED")
        val clearAt = funnel.indexOf("telecomUnmuteOrigin = null")
        assertTrue("ended-phase guard present before guard churn", endedAt >= 0 && endedAt < clearAt)
    }

    @Test
    fun funnel_noSipCall_noOp() {
        val guard = funnel.substringBefore("telecomUnmuteOrigin = null")
        assertTrue("no SIP call keeps arms, ended leg clears them", guard.contains("_sipActiveCall.value != null") && guard.contains("return"))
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

    // --------------------------------------- #1230 combined re-assert arms

    @Test
    fun funnel_capturesFlipBlessing_beforeClear() {
        // the platform flip's true->false echo may have blessed the per-leg
        // origin stamp before this transition callback: capture it before the
        // clear so the guarded re-assert still fires either way.
        val captureAt = funnel.indexOf("val origin = telecomUnmuteOrigin")
        val clearAt = funnel.indexOf("telecomUnmuteOrigin = null")
        assertTrue("flip blessing captured before clear", captureAt >= 0 && clearAt > captureAt)
        assertTrue(
            "blessing scoped to this primary leg inside the window",
            funnel.contains("origin.callId == leg.callId") &&
                funnel.contains("< AnswerFlipCooldown.WINDOW_MS")
        )
    }

    @Test
    fun ringSnapshot_seedsAtSimRingTime_latchBesideSnapshot() {
        val wiring = coordinatorSource.substringAfter("onSimRingMuteSeed = {")
            .substringBefore("sipRings = {")
        assertTrue("ring-time snapshot of muted SIP primary", wiring.contains("simRingMutedSipCallIds"))
        assertTrue("snapshot only muted primary", wiring.contains("leg.isMuted"))
        assertTrue("ring-time latch seed beside the snapshot", wiring.contains("seedMutedSinceRingLatch"))
        val snapshotAt = wiring.indexOf("simRingMutedSipCallIds = mutedIds")
        val seedAt = wiring.indexOf("seedMutedSinceRingLatch(mutedIds)")
        assertTrue("snapshot present", snapshotAt >= 0)
        assertTrue("latch seeded from snapshot ids", seedAt > snapshotAt)
    }

    @Test
    fun quietRingSeed_wired_noPause() {
        // gap B: the quiet-independent seed lambda seeds snapshot + latch and
        // carries no pause of its own; pause stays quiet-gated at the callback.
        val seed = coordinatorSource.substringAfter("onSimRingMuteSeed = {")
            .substringBefore("onSimRingEnded = {")
        assertTrue("seed snapshots muted primary", seed.contains("simRingMutedSipCallIds = mutedIds"))
        assertTrue("seed widens latch", seed.contains("seedMutedSinceRingLatch(mutedIds)"))
        assertFalse("seed carries no pause", seed.contains("pauseActiveSipCallIfAny"))
        assertTrue("ring-end clears arms", coordinatorSource.contains("onSimRingEnded = { clearSimRingMuteArms() }"))
    }

    @Test
    fun latch_seedsOnMuteTrueApply_whileSimRinging() {
        // gap A: both seeding origins funnel through applySipMute(true) — the
        // app toggle's true-apply (toggleSipMute -> applySipMute(next)) and a
        // Telecom-originated true-apply (onSipTelecomMuteUpdated muted=true ->
        // applySipMute(muted)) — so the single seeding site inside applySipMute
        // covers toggle-true and Telecom-true alike while a SIM call rings.
        val apply = body(
            coordinatorSource,
            "private fun applySipMute(muted: Boolean)",
            "fun onSipTelecomMuteUpdated"
        )
        assertTrue(
            "latch seeded on mute=true apply",
            apply.contains("mutedSinceRingSipCallIds = mutedSinceRingSipCallIds + updated.callId")
        )
        val seedAt = apply.indexOf("mutedSinceRingSipCallIds = mutedSinceRingSipCallIds + updated.callId")
        val gateAt = apply.indexOf("simCallRingingOrUnanswered()")
        assertTrue("seed present", seedAt >= 0)
        assertTrue("SIM-ringing gate present", gateAt >= 0)
        assertTrue("gate guards the seed", gateAt < seedAt)
        assertTrue("seed arms the muted primary only", apply.contains("updated.callId"))
        // both origins still funnel through the apply site
        val toggle = coordinatorSource.substringAfter("private fun toggleSipMute()")
            .substringBefore("private fun applySipMute")
        assertTrue("toggle true-apply funnels to applySipMute", toggle.contains("applySipMute(next)"))
        val handler = body(
            coordinatorSource,
            "fun onSipTelecomMuteUpdated(callId: String, muted: Boolean) {",
            "\n    fun setSipHold"
        )
        assertTrue("Telecom true-apply funnels to applySipMute", handler.contains("applySipMute(muted)"))
    }

    @Test
    fun funnel_consumesLatch_likeSnapshot() {
        // gap A: the funnel arms on the muted-since-ring latch and consumes it
        // exactly like the ring-time snapshot (read before the clear).
        assertTrue("latch arm in the re-assert condition", funnel.contains("mutedSinceRing"))
        assertTrue(
            "latch arm beside snapshot arm",
            funnel.contains("leg.callId in snapshot || leg.callId in latch")
        )
        val readAt = funnel.indexOf("val latch = mutedSinceRingSipCallIds")
        val clearAt = funnel.indexOf("mutedSinceRingSipCallIds = emptySet()")
        assertTrue("latch read present", readAt >= 0)
        assertTrue("latch clear present", clearAt >= 0)
        assertTrue("funnel reads latch before consuming it", readAt >= 0 && clearAt > readAt)
        assertTrue("snapshot cleared with latch", funnel.contains("simRingMutedSipCallIds = emptySet()"))
        val snapshotReadAt = funnel.indexOf("val snapshot = simRingMutedSipCallIds")
        val snapshotClearAt = funnel.indexOf("simRingMutedSipCallIds = emptySet()")
        assertTrue("snapshot read before clear", snapshotReadAt >= 0 && snapshotClearAt > snapshotReadAt)
    }

    @Test
    fun funnel_guardedReassert_conditionAndExclusion() {
        // guarded re-assert: every arm joins the condition and the genuine
        // user-unmute-long-before exclusion guards the push.
        assertTrue(
            "all four arms join the condition",
            funnel.contains("leg.isMuted || flipBlessed || leg.callId in snapshot || leg.callId in latch")
        )
        assertTrue("exclusion present", funnel.contains("userUnmutedLongBefore"))
        val excludeAt = funnel.indexOf("userUnmutedLongBefore")
        val pushAt = funnel.indexOf("sipConnections[leg.callId]?.setMuted(true)")
        assertTrue("push present", pushAt >= 0)
        assertTrue("exclusion guards the re-assert push", excludeAt >= 0 && excludeAt < pushAt)
        assertTrue(
            "exclusion reads the single-site unmute stamp outside the window",
            funnel.contains("sipLastUnmuteApplyAtMs[leg.callId]?.let")
        )
        assertTrue(
            "exclusion never fights a raced flip blessing",
            funnel.contains("!leg.isMuted && !flipBlessed")
        )
    }

    @Test
    fun funnel_earlyReturns_clearArms() {
        // hygiene: an answer that can never re-assert (ended/idle primary, no
        // primary SIP connection) clears the ring-time arms instead of leaving
        // them stale; the no-SIP-call return keeps arms until ring-end clear.
        val ended = funnel.substringAfter("CallPhase.ENDED").substringBefore("val origin = telecomUnmuteOrigin")
        assertTrue("ended/idle return clears arms", ended.contains("clearSimRingMuteArms()"))
        val nullConnection = funnel.substringAfter("sipConnections[leg.callId] == null")
            .substringBefore("val flipBlessed")
        assertTrue("null-connection leg skipped, other legs still evaluated", nullConnection.contains("continue"))
        assertTrue("funnel evaluates secondary leg too (promotion path 2)", funnel.contains("_sipSecondaryLeg.value"))
        val guard = funnel.substringBefore("telecomUnmuteOrigin = null")
        assertTrue("no SIP call keeps arms until ring-end clear", guard.contains("_sipActiveCall.value != null"))
    }

    @Test
    fun unmuteStamp_singleApplySite_coversAppToggleUnmute() {
        // gap C: every genuine unmute off a muted SIP call is stamped at the
        // single applySipMute site, app-toggle unmute included, so the funnel's
        // userUnmutedLongBefore exclusion protects a genuine app unmute.
        val apply = body(
            coordinatorSource,
            "private fun applySipMute(muted: Boolean)",
            "fun onSipTelecomMuteUpdated"
        )
        assertTrue(
            "unmute recorded at the apply site",
            apply.contains("sipLastUnmuteApplyAtMs[updated.callId] = SystemClock.elapsedRealtime()")
        )
        assertTrue("record fires off a muted call", apply.contains("!muted && info.isMuted"))
        val handler = body(
            coordinatorSource,
            "fun onSipTelecomMuteUpdated(callId: String, muted: Boolean) {",
            "\n    fun setSipHold"
        )
        assertTrue(
            "Telecom-only duplicate record removed from the handler",
            !handler.contains("sipLastUnmuteApplyAtMs[callId]")
        )
        val toggle = coordinatorSource.substringAfter("private fun toggleSipMute()")
            .substringBefore("private fun applySipMute")
        assertTrue("app-toggle unmute reaches the apply site", toggle.contains("applySipMute(next)"))
    }

    @Test
    fun cellularListener_seedsMuteArms_regardlessOfQuiet_beforeDetect() {
        // gap B: the quiet/silent gate must not skip the ring-time mute-arm
        // seed, and the seed must exist before the already-answered-at-add
        // funnel can fire.
        val seedAt = cellularSource.indexOf("onSimRingMuteSeed()")
        assertTrue("quiet-independent seed invoked", seedAt >= 0)
        assertTrue(
            "seed rides incoming-or-ringing observation",
            cellularSource.contains("isIncomingSimCall(call) || call.stateCompat() == Call.STATE_RINGING")
        )
        val detectAt = cellularSource.indexOf("detectSimCallAnswered(call, call.stateCompat(), fromAdd = true)")
        assertTrue("funnel detect present", detectAt >= 0)
        assertTrue("seed precedes the add-time funnel", seedAt < detectAt)
        assertTrue(
            "pause stays quiet-gated",
            cellularSource.contains("isIncoming && !quiet) {")
        )
        assertTrue("pause callback still wired", cellularSource.contains("onCellularAnsweredWhileSipActive()"))
    }
    @Test
    fun ringEnded_clearGuardedByRemainingRingingCall() {
        // D1: releasing one unanswered SIM ring must not clear arms while
        // another tracked SIM call still rings/unanswered.
        val release = cellularSource.substringAfter("private fun releaseCall(call: Call): Boolean {")
            .substringBefore("val callback = callbacks.remove(call)")
        assertTrue("ring-ended guarded by remaining-ringing check",
            release.contains("calls.none { it !== call && isRingingOrUnanswered(it) }"))
        assertTrue("guard precedes the ring-ended invoke",
            release.indexOf("calls.none") >= 0 && release.indexOf("calls.none") < release.indexOf("onSimRingEnded()"))
    }

    @Test
    fun ringSeed_readsBothSipSlots_andRecentUnmuteStamp() {
        // D2 + D4: seed judges primary AND secondary slots by their own mute
        // state, and widens to legs unmuted within the window (late-bind
        // already-answered add: artefact unmute already applied+stamped).
        val seed = coordinatorSource.substringAfter("onSimRingMuteSeed = {")
            .substringBefore("onSimRingEnded = {")
        assertTrue("seed reads secondary slot", seed.contains("_sipSecondaryLeg.value"))
        assertTrue("seed widens on fresh unmute stamp", seed.contains("sipLastUnmuteApplyAtMs[leg.callId]"))
    }

    @Test
    fun serviceDestroyed_clearsSimAnswerDetectionMaps() {
        // D3: teardown clears the per-call answer-detection maps beside the
        // other per-call maps, so a rebind cannot suppress the funnel via
        // stale simCallAnswerFired entries.
        val teardown = cellularSource.substringAfter("fun onServiceDestroyed() {")
            .substringBefore("private fun clearServiceState()")
        assertTrue("prev-states cleared", teardown.contains("simCallPrevStates.clear()"))
        assertTrue("rang-seen cleared", teardown.contains("simCallRangSeen.clear()"))
        assertTrue("answer-fired cleared", teardown.contains("simCallAnswerFired.clear()"))
    }
}
