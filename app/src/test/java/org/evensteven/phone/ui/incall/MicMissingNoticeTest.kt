package org.evensteven.phone.ui.incall

import java.io.File
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.LocalHoldState
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1221: answering (or dialing) a SIP call without RECORD_AUDIO must not be
 * silent — the call screen says the other side cannot hear you and offers the
 * microphone allow action. Host-side pins only (no Robolectric/Compose UI
 * infra in this repo): pure-logic pins on [MicNoticeDecisions.showsMicNotice]
 * plus source-presence pins for the notice card, its PROPOSED wording and the
 * allow wiring (permission-flow precedents: PermissionAppInfoTest /
 * InCallSwitchCameraTileTest).
 *
 * Wording below is Shri-approved (#1249mic words).
 */
class MicMissingNoticeTest {

    private companion object {
        private const val MIC = "android.permission.RECORD_AUDIO"
    }

    private val screen: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt")
    ).first { it.exists() }.readText()

    private val activity: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt")
    ).first { it.exists() }.readText()

    private val decisions: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/MicNoticeDecisions.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/MicNoticeDecisions.kt")
    ).first { it.exists() }.readText()

    private val strings: String = listOf(
        File("src/main/res/values/strings.xml"),
        File("app/src/main/res/values/strings.xml")
    ).first { it.exists() }.readText()

    private fun sip(
        phase: CallPhase,
        isIncoming: Boolean = false,
        isMuted: Boolean = false,
        localHold: LocalHoldState = LocalHoldState.IDLE,
        remoteHold: Boolean = false
    ) = UnifiedCallInfo(
        callId = "c",
        transportType = CallTransportType.SIP,
        lineId = null,
        lineLabel = "Lab",
        remoteNumber = "5550100",
        remoteName = "Lab",
        isIncoming = isIncoming,
        phase = phase,
        isMuted = isMuted,
        localHold = localHold,
        remoteHold = remoteHold
    )

    // ------------------------------------------------------- (a) notice shows without mic

    @Test
    fun incomingAnsweredSipActiveWithoutMicShowsNotice() {
        assertTrue(
            MicNoticeDecisions.showsMicNotice(sip(CallPhase.ACTIVE, isIncoming = true), micGranted = false)
        )
        assertTrue(
            MicNoticeDecisions.showsMicNotice(sip(CallPhase.CONNECTING, isIncoming = true), micGranted = false)
        )
    }

    @Test
    fun outgoingSipActiveWithoutMicShowsNoticeRegardlessOfDirection() {
        assertTrue(
            MicNoticeDecisions.showsMicNotice(sip(CallPhase.ACTIVE, isIncoming = false), micGranted = false)
        )
        assertTrue(
            MicNoticeDecisions.showsMicNotice(sip(CallPhase.CONNECTING, isIncoming = false), micGranted = false)
        )
    }

    @Test
    fun noticeCardWithApprovedWordingAndAllowButtonIsComposed() {
        assertTrue(
            "mic notice card testTag missing from the call screen",
            screen.contains("InCallTags.MIC_NOTICE")
        )
        assertTrue(
            "notice title must be the localized mic_missing_notice_title",
            screen.contains("stringResource(R.string.mic_missing_notice_title)")
        )
        assertTrue(
            "notice body must be the localized mic_missing_notice_body",
            screen.contains("stringResource(R.string.mic_missing_notice_body)")
        )
        assertTrue(
            "allow button must carry its event/test tag",
            screen.contains("InCallTags.MIC_NOTICE_ALLOW")
        )
        assertTrue(
            "allow button label must be the localized mic_missing_notice_allow",
            screen.contains("stringResource(R.string.mic_missing_notice_allow)")
        )
        assertTrue(
            "the card must be gated on the notice decision",
            screen.contains("showMicNotice")
        )
    }

    @Test
    fun proposedWordingIsPlainEnglishInBaseStrings() {
        assertTrue(strings.contains("<string name=\"mic_missing_notice_title\">Microphone permission is off</string>"))
        assertTrue(
            strings.contains(
                "<string name=\"mic_missing_notice_body\">The other person can\\'t hear you</string>"
            )
        )
        assertTrue(strings.contains("<string name=\"mic_missing_notice_reason\">RECORD_AUDIO · PERMISSION_DENIED</string>"))
        assertTrue(strings.contains("<string name=\"mic_missing_notice_allow\">Allow microphone</string>"))
    }

    @Test
    fun allowTapIsWiredThroughTheActivity() {
        assertTrue(
            "PixelInCallScreen must expose the allow action",
            screen.contains("onAllowMic: () -> Unit")
        )
        assertTrue(
            "the activity must pass the allow action to the screen",
            activity.contains("onAllowMic =")
        )
        assertTrue(
            "the allow action must funnel into the #981 permission-or-app-info seam",
            activity.contains("rememberPermissionOrAppInfo")
        )
        assertTrue(
            "the allow action must request RECORD_AUDIO",
            activity.contains("Manifest.permission.RECORD_AUDIO")
        )
    }

    // ------------------------------------------------------- (b) no notice with mic granted

    @Test
    fun grantedMicNeverShowsNoticeOnAnyPhase() {
        for (phase in CallPhase.entries) {
            assertFalse(
                "phase ${phase.name} must not warn when the mic is granted",
                MicNoticeDecisions.showsMicNotice(sip(phase), micGranted = true)
            )
        }
    }

    @Test
    fun grantedMicNeverShowsNoticeOnIncomingAnswered() {
        assertFalse(MicNoticeDecisions.showsMicNotice(sip(CallPhase.ACTIVE, isIncoming = true), micGranted = true))
        assertFalse(MicNoticeDecisions.showsMicNotice(sip(CallPhase.CONNECTING, isIncoming = true), micGranted = true))
    }

    @Test
    fun noticeStaysOffWhileTheCallRingsDialingOrEnding() {
        for (phase in listOf(
                CallPhase.IDLE, CallPhase.DIALING, CallPhase.RINGING, CallPhase.INCOMING,
                CallPhase.ON_HOLD, CallPhase.DISCONNECTING, CallPhase.ENDED
            )) {
            assertFalse(
                "phase ${phase.name} must not warn before the call is active/answering",
                MicNoticeDecisions.showsMicNotice(sip(phase), micGranted = false)
            )
        }
    }

    @Test
    fun cellularCallsNeverShowTheSipMicNotice() {
        val cellular = sip(CallPhase.ACTIVE).copy(transportType = CallTransportType.CELLULAR)
        assertFalse(MicNoticeDecisions.showsMicNotice(cellular, micGranted = false))
        assertFalse(MicNoticeDecisions.showsMicNotice(null, micGranted = false))
    }

    @Test
    fun deliberateMuteOrHeldNeverShowsTheNotice() {
        assertFalse(MicNoticeDecisions.showsMicNotice(sip(CallPhase.ACTIVE, isMuted = true), micGranted = false))
        assertFalse(MicNoticeDecisions.showsMicNotice(sip(CallPhase.ACTIVE, localHold = LocalHoldState.HELD), micGranted = false))
        assertFalse(MicNoticeDecisions.showsMicNotice(sip(CallPhase.ACTIVE, remoteHold = true), micGranted = false))
        // a held call reports ON_HOLD even before the local state confirms
        assertFalse(MicNoticeDecisions.showsMicNotice(sip(CallPhase.ON_HOLD, localHold = LocalHoldState.IDLE), micGranted = false))
        // pending resume keeps the held display until SIP confirms
        assertFalse(MicNoticeDecisions.showsMicNotice(sip(CallPhase.ACTIVE, localHold = LocalHoldState.PENDING_RESUME), micGranted = false))
        assertFalse(MicNoticeDecisions.showsMicNotice(sip(CallPhase.ON_HOLD, localHold = LocalHoldState.UNCERTAIN), micGranted = false))
    }

    @Test
    fun pendingHoldWindowStillShowsTheNoticeWhileTheCallIsLive() {
        // PENDING_HOLD stays unheld while it awaits confirmation: the call is
        // still live during that window, so a missing mic still warns.
        assertTrue(MicNoticeDecisions.showsMicNotice(sip(CallPhase.ACTIVE, localHold = LocalHoldState.PENDING_HOLD), micGranted = false))
    }

    @Test
    fun uncertainResumeKeepsPhaseActiveAndStillWarns() {
        // accepted-but-unconfirmed resume: connected() flips phase ACTIVE
        // while localHold stays UNCERTAIN; the call is live again there.
        assertTrue(MicNoticeDecisions.showsMicNotice(sip(CallPhase.ACTIVE, localHold = LocalHoldState.UNCERTAIN), micGranted = false))
    }

    // ------------------------------------------------------- (c) permanent deny opens App info

    @Test
    fun permanentDenyWithoutRationaleOpensAppInfo() {
        assertTrue(
            org.evensteven.phone.ui.MainPermissionDecisions.shouldOpenAppInfo(
                denied = setOf(MIC),
                rationaleBefore = emptySet(),
                rationaleAfter = emptySet()
            )
        )
    }

    @Test
    fun denialWithRationaleStaysInsideTheAppForAnotherAsk() {
        assertFalse(
            org.evensteven.phone.ui.MainPermissionDecisions.shouldOpenAppInfo(
                denied = setOf(MIC),
                rationaleBefore = emptySet(),
                rationaleAfter = setOf(MIC)
            )
        )
        assertFalse(
            org.evensteven.phone.ui.MainPermissionDecisions.shouldOpenAppInfo(
                denied = setOf(MIC),
                rationaleBefore = setOf(MIC),
                rationaleAfter = emptySet()
            )
        )
    }

    @Test
    fun appInfoIntentActionIsTheDetailsSettingsPage() {
        val seam = File(
            listOf(
                "src/main/java/org/evensteven/phone/ui/PermissionOrAppInfo.kt",
                "app/src/main/java/org/evensteven/phone/ui/PermissionOrAppInfo.kt"
            ).first { File(it).exists() }
        ).readText()
        assertTrue(
            "App info must open ACTION_APPLICATION_DETAILS_SETTINGS for this package",
            seam.contains("Settings.ACTION_APPLICATION_DETAILS_SETTINGS") &&
                seam.contains("Uri.fromParts(\"package\", context.packageName, null)")
        )
    }

    @Test
    fun noticeTagsAreDeclaredOnceInTheTagRegistry() {
        val tags = File(
            listOf(
                "src/main/java/org/evensteven/phone/ui/incall/InCallEventSites.kt",
                "ui/src/main/java/org/evensteven/phone/ui/incall/InCallEventSites.kt",
                "../ui/src/main/java/org/evensteven/phone/ui/incall/InCallEventSites.kt",
                "app/src/main/java/org/evensteven/phone/diagnostics/InCallEventSites.kt"
            ).first { File(it).exists() }
        ).readText()
        assertTrue(tags.contains("MIC_NOTICE = \"incall_mic_notice\""))
        assertTrue(tags.contains("MIC_NOTICE_ALLOW = \"incall_mic_notice_allow\""))
        assertTrue(
            "the pure gate must expose the decision for host pins",
            decisions.contains("fun showsMicNotice(")
        )
        assertEquals(0, decisions.lines().count { it.contains("checkSelfPermission") })
    }
}
