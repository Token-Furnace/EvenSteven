package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #844: the ring decision is only as good as what it is told. The behaviour is
 * tested in RingArbiterTest; these source pins (precedent:
 * CrossTransportCoordinatorOrderingTest) keep the callers' order.
 */
class IncomingRingWiringTest {
    private fun source(path: String): String =
        listOf(File("src/main/java/org/evensteven/phone/$path"), File("app/src/main/java/org/evensteven/phone/$path"))
            .first { it.exists() }.readText()

    private val coordinator = source("service/UnifiedCallCoordinator.kt")
    private val controller = source("service/IncomingRingController.kt")
    private val cellular = source("telecom/CellularCallManager.kt")

    private fun assertOrder(text: String, first: String, second: String) {
        assertTrue("missing: $first", first in text)
        assertTrue("missing: $second", second in text)
        assertTrue("'$first' must come before '$second'", text.indexOf(first) < text.indexOf(second))
    }

    @Test
    fun promotingTheSecondSipLegNeverPublishesNoCall() {
        val clear = coordinator.substringAfter("private fun clearSipActiveCall")
            .substringBefore("SipForegroundService.showOngoingCallNotification")
        assertFalse("_sipActiveCall.value = null" in clear)
        val promotion = clear.substringAfter("val promoted = _sipSecondaryLeg.value")
        assertOrder(promotion, "_sipActiveCall.value = promoted", "_sipSecondaryLeg.value = null")
    }

    // #827: a ringing SIM call never parks the active SIP call. The ring
    // decision still runs for the incoming call (so it gets the call-waiting
    // tone beside the live SIP call), but no hold is requested at ring time.
    @Test
    fun ringingSimCallDoesNotParkTheActiveSipCall() {
        val onAdded = cellular
            .substringAfter("val isIncoming = call.stateCompat() == Call.STATE_RINGING")
            .substringBefore("refreshState()")
        assertTrue("incomingRing.sync()" in onAdded)
        assertFalse("onCellularAnsweredWhileSipActive()" in onAdded)
        // The answer callback survives only for a quiet call answered outside
        // the app (refreshState), where parking at answer time is correct.
        val answeredQuietly = cellular.substringAfter("val answeredQuietly = calls.filter {")
            .substringBefore("onCellularAnsweredWhileSipActive()")
        assertTrue("screened.onAnswered(it)" in answeredQuietly)
    }

    // #827: SIP is parked when the SIM call is answered — in the app's own
    // answer dispatch (before the cellular answer) and on the snapshot
    // ringing -> ACTIVE transition (answers made outside the app).
    @Test
    fun sipIsParkedOnlyWhenTheSimCallIsAnswered() {
        val answer = coordinator.substringAfter("fun answerCurrentOrById(")
            .substringBefore("fun declineCurrentOrById(")
        assertOrder(answer, "pauseActiveSipCallIfAny()", "cellularCallManager.answer(callId)")
        val snapshots = coordinator.substringAfter("var lastCellularPhase").substringBefore("crossTransportHolds.onCellularSnapshot(")
        assertOrder(snapshots, "isCellularAnswerTransition(lastCellularPhase, cell.phase)", "lastCellularPhase = cell?.phase")
        assertTrue("pauseActiveSipCallIfAny()" in snapshots)
        // A Telecom-requested hold while the SIM call only rings is refused
        // in setSipHold, before any app-park bookkeeping.
        val setHold = coordinator.substringAfter("fun setSipHold(")
        assertOrder(setHold, "isTelecomHoldWhileSimRinging(", "sipParkedByApp = null")
    }

    @Test
    fun aCallTheAppParkedCountsAsAttendedUntilTheUserParksIt() {
        assertOrder(coordinator.substringAfter("fun setSipHold("), "sipParkedByApp = null", "pendingHolds.join(")
        assertOrder(coordinator.substringAfter("fun pauseActiveSipCallIfAny("), "setSipHold(", "sipParkedByApp = sip.callId")
        assertTrue("parkedByApp = call.callId == sipParkedByApp" in coordinator)
        // Our own hold, still pending when the next SIM call comes in, is not the user's.
        assertOrder(coordinator.substringAfter("fun pauseActiveSipCallIfAny("), "sipParkedByApp != sip.callId", "setSipHold(")
        val snapshots = coordinator.substringAfter("var lastCellularPhase").substringBefore("crossTransportHolds.onCellularSnapshot(")
        assertOrder(snapshots, "RingPolicy.userParkedSimCall(", "sipParkedByApp = null")
        assertOrder(snapshots, "sipParkedByApp = null", "lastCellularPhase = cell?.phase")
        assertTrue("otherSimCall = snap.secondary != null" in snapshots)
    }

    @Test
    fun anAnswerIsKnownBeforeTheCallChanges() {
        assertOrder(
            coordinator.substringAfter("fun answerSipCall("),
            "incomingRing.answered(",
            "_sipActiveCall.value = updated",
        )
        assertOrder(cellular.substringAfter("private fun dispatch("), "incomingRing.answered(", "target.answer(")
    }

    @Test
    fun telecomsSilenceForASipCallIsCheckedForOurOwnEcho() {
        val silenced = coordinator.substringAfter("fun onSipRingSilenced(").substringBefore("\n    }")
        assertTrue("RingSilenceEcho.Listener.SIP_CONNECTION" in silenced)
        assertFalse("onSipRingSilenced(" in coordinator.replaceFirst("fun onSipRingSilenced(", ""))
    }

    @Test
    fun gapsInAnotherAppsVoiceAreBridgedWhereThePhonesAudioIsRead() {
        val read = controller.substringAfter("private fun readPhoneAudio(").substringBefore("\n    }")
        assertTrue("voiceStream = voiceHold.talking(plays || records, now)" in read)
    }

    @Test
    fun onlyASignalToneIsExcusedAsOurEnginesEndTone() {
        val read = controller.substringAfter("private fun readPhoneAudio(").substringBefore("\n    }")
        assertTrue("val endTone = engineEndTone.mayPlay(calls, now)" in read)
        assertTrue("USAGE_VOICE_COMMUNICATION in usages ||" in read)
        assertTrue("(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING in usages && !endTone)" in read)
    }

    @Test
    fun theFullRingNeverWaitsForTheWaitingToneToFade() {
        val stop = controller.substringAfter("private fun stopLocked() {").substringBefore("\n    }")
        assertTrue("waitingTone?.let { tone -> toneReleases.execute { runCatching { tone.release() } } }" in stop)
        assertFalse("waitingTone?.release()" in controller)
        // One slow release must not keep the next tone beeping.
        assertTrue("toneReleases = Executors.newCachedThreadPool()" in controller)
    }

    @Test
    fun thePhonesAudioIsWatchedWhileTheEngineKeepsTheModeOfAnEndedCall() {
        val sync = controller.substringAfter("fun sync() {").substringBefore("\n    }")
        assertTrue("if (sound != null || decision.awaitsSipRelease) mainHandler.postDelayed(recheck, RECHECK_MS)" in sync)
    }

    @Test
    fun screeningReachesTheRingDecisionOfBothTransports() {
        val sip = coordinator.substringAfter("private fun sipRingCalls()").substringBefore("\n        }")
        assertTrue("screenedSilent = call.ringsQuietly" in sip)
        assertTrue("screeningTone = call.usesScreeningTone" in sip)
        val sim = cellular.substringAfter("private fun ringCalls()").substringBefore("\n    }")
        assertTrue("screened.isQuiet(call)" in sim)
        assertTrue("screeningTone = screened.note(call)" in sim)
        // Hidden calls too, or Android's own ringer would not be kept quiet for them.
        assertFalse("topLevelCalls()" in sim)
        assertOrder(cellular.substringAfter("val isIncoming = call.stateCompat()"), "screenRingingCall(call)", "incomingRing.sync()")
        // Every line's settings go through the one place that knows the tone for unwanted callers.
        assertTrue(controller.split("repository.get(").size == 3)
    }
}
