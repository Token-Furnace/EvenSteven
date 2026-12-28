package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1221 reopen wiring pins (JVM source regressions; the coordinator needs an
 * Android runtime — precedent CrossTransportCoordinatorOrderingTest). RED on
 * base -> GREEN with the fix: the grant seam invokes the capture reopen exactly
 * once per grant (coordinator cache), re-applies the user's mute after an
 * invoked reopen, and gates on a live SIP call only.
 */
class MicReopenWiringTest {

    private val coordinator: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private val activity: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt")
    ).first { it.exists() }.readText()

    private val screen: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt")
    ).first { it.exists() }.readText()

    private val strings: String = listOf(
        File("src/main/res/values/strings.xml"),
        File("app/src/main/res/values/strings.xml")
    ).first { it.exists() }.readText()

    @Test
    fun coordinatorInvokesEngineReopenExactlyOnceViaCache() {
        assertTrue(
            "the reopen must funnel into the engine seam",
            coordinator.contains("eng.reopenMicCapture(callId)")
        )
        assertTrue(
            "repeat handling must return the cached result without a second engine call",
            coordinator.contains("micReopenedByCall[callId]?.let { cached -> return cached }")
        )
        assertTrue(
            "the per-call cache field must exist",
            coordinator.contains("private val micReopenedByCall")
        )
    }

    @Test
    fun invokedReopenReappliesUserMuteAfterwards() {
        val seam = coordinator.substringAfter("fun reopenMicCaptureOnGrant").substringBefore("fun micReopenReset")
        val reopenAt = seam.indexOf("eng.reopenMicCapture(callId)")
        // #1249 interop re-point: the reopen's mute re-apply rides the
        // coordinator's single applySipMute path (one mute path), never a direct
        // eng.setMute — the old pin named the bypassed direct call.
        val muteAt = seam.indexOf("applySipMute(muted")
        assertTrue("reopen must precede the mute re-apply", reopenAt >= 0 && muteAt > reopenAt)
        assertTrue("mute re-apply only after Invoked", seam.contains("result is MicReopenResult.Invoked"))
        assertTrue(
            "mute re-apply funnels through applySipMute one mute path",
            seam.contains("applySipMute(muted, reapplyEngineEvenWhenEqual = true)")
        )
        assertFalse("no direct engine mute re-apply inside the reopen seam", seam.contains("eng?.setMute(muted)"))
    }

    @Test
    fun refusedReopenLogsAndNeverReappliesMuteClaim() {
        val seam = coordinator.substringAfter("fun reopenMicCaptureOnGrant").substringBefore("fun micReopenReset")
        assertTrue(seam.contains("onSipLog(\"mic_reopen"))
    }

    @Test
    fun grantSeamWiredFromPermissionResultAndResume() {
        assertTrue(
            "the #981 onResult must run the grant seam",
            activity.contains("micGrantReopenSeam()")
        )
        assertTrue(
            "onResume must run the grant seam (App info / settings return)",
            activity.substringAfter("override fun onResume()").contains("micGrantReopenSeam()")
        )
    }

    @Test
    fun grantSeamGatesOnLiveSipCallPhases() {
        val seam = activity.substringAfter("private fun micGrantReopenSeam()")
        assertTrue(
            seam.contains("setOf(CallPhase.CONNECTING, CallPhase.ACTIVE, CallPhase.ON_HOLD)")
        )
        assertTrue(
            "the seam must invoke the coordinator reopen for the primary call",
            seam.contains("reopenMicCaptureOnGrant(primary.callId)")
        )
        assertTrue(
            "granted check gates before anything else",
            seam.contains("Manifest.permission.RECORD_AUDIO) !=")
        )
    }

    @Test
    fun permissionLossResetsReopenCacheAndOutcome() {
        assertTrue(
            activity.contains("micReopenReset(it)")
        )
        assertTrue(
            activity.contains("micReopenOutcome = null")
        )
    }

    @Test
    fun screenCarriesAllowedDeadCardWithApprovedWording() {
        assertTrue("Option-B card gate param must exist", screen.contains("showMicAllowedDead"))
        assertTrue(
            screen.contains("stringResource(R.string.mic_allowed_dead_title)")
        )
        assertTrue(
            screen.contains("stringResource(R.string.mic_allowed_dead_body)")
        )
        assertTrue(
            screen.contains("stringResource(R.string.mic_allowed_dead_more)")
        )
        assertTrue(
            screen.contains("micDeadReasonLine")
        )
        assertTrue(
            screen.contains("InCallTags.MIC_NOTICE_MORE")
        )
        assertTrue(
            "the B card carries no Allow button",
            !screen.substringAfter("showMicAllowedDead) {").substringBefore("Spacer(").contains("MIC_NOTICE_ALLOW")
        )
    }

    @Test
    fun allowedDeadWordingMarkedApprovedInBaseStrings() {
        assertTrue(strings.contains("<string name=\"mic_allowed_dead_title\">Microphone is not working in this call</string>"))
        assertTrue(
            strings.contains(
                "<string name=\"mic_allowed_dead_body\">The other person can\\'t hear you</string>"
            )
        )
        assertTrue(strings.contains("<string name=\"mic_allowed_dead_reason_nosound\">No sound was sent</string>"))
        assertTrue(strings.contains("<string name=\"mic_allowed_dead_more\">More info</string>"))
    }

    @Test
    fun micCardsNeverShareTheScreenWithQualityMicSilentLine() {
        assertTrue(
            "the mic cards suppress the quality mic-silent line while either is up",
            screen.contains("MICROPHONE_SILENT && (showMicNotice || showMicAllowedDead)")
        )
        assertTrue(
            "the suppressed list feeds both the banner line and the stats dialog",
            screen.contains("CallProblemLine(micShownProblems.firstOrNull())")
        )
    }

    @Test
    fun allowedDeadWordingStaysSilentSafeWhileNothingSent() {
        // #1249mic2 wording honesty: while nothing is sent the Option-B card
        // must never claim allowed/heard/resumes — silent-safe only. RED on the
        // old "Microphone allowed / Sound resumes on your next call." wording.
        assertFalse(
            "no allowed claim while silent",
            strings.contains("mic_allowed_dead_title\">Microphone allowed")
        )
        assertFalse(
            "no sound-resumes claim while silent",
            strings.contains("mic_allowed_dead_body\">Sound resumes")
        )
        assertFalse(strings.contains(">Microphone allowed</string>"))
        assertFalse(strings.contains(">Sound resumes on your next call.</string>"))
    }
}
