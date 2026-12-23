package org.evensteven.phone.ui.contacts

import org.evensteven.phone.ui.incall.offersVideoTurnOff
import org.evensteven.phone.sip.VIDEO_ANSWER_PORT_ZERO_REASON
import org.evensteven.phone.service.SipCallTransitions
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.CallPhase
import java.io.File
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SipLineDescriptor
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.sip.VideoButtonReason
import org.evensteven.phone.sip.VideoButtonState
import org.evensteven.phone.ui.recentsVideoEligibility
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #750 Part B slice 5: pure video-button eligibility sourcing for the
 * contacts card and the call log. The shared predicate itself is pinned in
 * sip-api; these tests pin how each surface derives its inputs.
 */
class VideoButtonSurfacesTest {

    private val simId = CallLineId.Sim(
        "com.android.phone", "com.android.phone.TelephonyConnectionService", "sim_sub_1", 0,
    )

    private fun sip(
        id: String = "sip-1",
        enabled: Boolean = true,
        registered: Boolean = true,
        video: Boolean = true,
    ) = SipLineDescriptor(
        accountId = id,
        displayName = id,
        username = "u",
        domain = "pbx.example.com",
        enabled = enabled,
        registrationState = if (registered) RegistrationState.REGISTERED else RegistrationState.UNREGISTERED,
        videoEnabled = video,
    )

    private fun lines(
        sips: List<SipLineDescriptor> = listOf(sip()),
        sims: List<SimLineDescriptor> = listOf(SimLineDescriptor(simId, 0, "SIM 1")),
    ) = AvailableLinesSnapshot(sims = sims, sips = sips)

    private fun record(lineId: CallLineId?) = UnifiedCallRecord(
        uniqueKey = "k1",
        transportType = if (lineId is CallLineId.Sip) CallTransportType.SIP else CallTransportType.CELLULAR,
        lineId = lineId,
        lineLabel = "L",
        remoteNumber = "+15550100",
        remoteName = "Bob",
        direction = CallDirection.OUTGOING,
        timestampMs = 0L,
        durationSec = 0L,
    )

    // ------------------------------------------------------------- contacts

    @Test
    fun contactOptionsCarryVideoEnabledFromDescriptor() {
        val options = ContactCardPresentation.lineOptionsFor(
            lines(sips = listOf(sip(video = true), sip(id = "sip-2", video = false))),
        )
        val byId = options.filter { it.kind == ContactLineKind.SIP }.associateBy { it.lineId }
        assertTrue(byId.getValue(CallLineId.Sip("sip-1")).videoEnabled)
        assertFalse(byId.getValue(CallLineId.Sip("sip-2")).videoEnabled)
        // SIM options never carry video permission.
        assertTrue(options.filter { it.kind == ContactLineKind.SIM }.none { it.videoEnabled })
    }

    @Test
    fun contactSipOptionEligibilityMatrix() {
        val snapshot = lines(
            sips = listOf(
                sip(id = "sip-on", video = true),
                sip(id = "sip-off", registered = false, video = true),
                sip(id = "sip-novideo", video = false),
            ),
        )
        val options = ContactCardPresentation.lineOptionsFor(snapshot)
            .filter { it.kind == ContactLineKind.SIP }
            .associateBy { (it.lineId as CallLineId.Sip).accountId }

        val on = ContactCardVideoEligibility.forLineOption(options.getValue("sip-on"), snapshot)
        assertEquals(VideoButtonState.VISIBLE, on.state)

        val off = ContactCardVideoEligibility.forLineOption(options.getValue("sip-off"), snapshot)
        assertEquals(VideoButtonState.GREY, off.state)
        assertEquals(VideoButtonReason.OFFLINE, off.reason)

        val noVideo = ContactCardVideoEligibility.forLineOption(options.getValue("sip-novideo"), snapshot)
        assertEquals(VideoButtonState.GREY, noVideo.state)
        assertEquals(VideoButtonReason.NOT_VIDEO_LINE, noVideo.reason)
    }

    @Test
    fun contactSimOptionNeverShowsVideoButton() {
        val snapshot = lines()
        val simOption = ContactCardPresentation.lineOptionsFor(snapshot)
            .single { it.kind == ContactLineKind.SIM }
        assertEquals(
            VideoButtonState.HIDDEN,
            ContactCardVideoEligibility.forLineOption(simOption, snapshot).state,
        )
    }

    @Test
    fun contactNoVideoAccountHidesAllOptions() {
        val snapshot = lines(sips = listOf(sip(video = false)))
        val option = ContactCardPresentation.lineOptionsFor(snapshot)
            .single { it.kind == ContactLineKind.SIP }
        assertEquals(
            VideoButtonState.HIDDEN,
            ContactCardVideoEligibility.forLineOption(option, snapshot).state,
        )
    }

    // -------------------------------------------------------------- recents

    @Test
    fun recentsSipRecordEligibilityFollowsItsAccount() {
        val snapshot = lines(
            sips = listOf(
                sip(id = "sip-on", video = true),
                sip(id = "sip-novideo", video = false),
                sip(id = "sip-off", registered = false, video = true),
            ),
        )
        val on = recentsVideoEligibility(record(CallLineId.Sip("sip-on")), snapshot)
        assertEquals(VideoButtonState.VISIBLE, on.state)

        val noVideo = recentsVideoEligibility(record(CallLineId.Sip("sip-novideo")), snapshot)
        assertEquals(VideoButtonState.GREY, noVideo.state)
        assertEquals(VideoButtonReason.NOT_VIDEO_LINE, noVideo.reason)

        val off = recentsVideoEligibility(record(CallLineId.Sip("sip-off")), snapshot)
        assertEquals(VideoButtonState.GREY, off.state)
        assertEquals(VideoButtonReason.OFFLINE, off.reason)
    }

    @Test
    fun recentsSimAndUnresolvedRecordsHideButton() {
        val snapshot = lines()
        assertEquals(
            VideoButtonState.HIDDEN,
            recentsVideoEligibility(record(simId), snapshot).state,
        )
        assertEquals(
            VideoButtonState.HIDDEN,
            recentsVideoEligibility(record(null), snapshot).state,
        )
        assertEquals(
            VideoButtonState.HIDDEN,
            recentsVideoEligibility(record(CallLineId.Sip("deleted-account")), snapshot).state,
        )
    }

    @Test
    fun recentsNoVideoAccountHidesButton() {
        val snapshot = lines(sips = listOf(sip(video = false)))
        assertEquals(
            VideoButtonState.HIDDEN,
            recentsVideoEligibility(record(CallLineId.Sip("sip-1")), snapshot).state,
        )
    }

    // ------------------------------------------- wiring (source pins) and offer

    private fun source(path: String) = File("src/main/java/org/evensteven/phone/$path").readText()

    @Test
    fun contactsAndRecentsVideoButtonsGoThroughTheCameraRequest() {
        val main = source("ui/MainActivity.kt")
        val card = main.substringAfter("ContactCardSheet(").substringAfter("onCallVideoViaLine = {")
        assertTrue(card.substringBefore("onOpenInDialpad").contains("placeVideoCall("))
        val recents = main.substringAfter("onCallVideoRecord = {").substringBefore("MainTab.CONTACTS")
        assertTrue(recents.contains("placeVideoCall("))
        val helper = main.substringAfter("val placeVideoCall").substringBefore("val placeCallAndCloseDialpad")
        assertTrue(helper.contains("withCameraForVideo(true)"))
        // One launch site: no second copy of the permission request.
        assertEquals(1, main.split("cameraPermissionLauncher.launch(").size - 1)
    }

    @Test
    fun failureBannerGetsTurnOffAndSupportMessage() {
        val banner = source("ui/incall/InCallScreen.kt")
            .substringAfter("shouldShowVideoFailureBanner(call)").substringBefore("Secondary / Held")
        assertTrue(banner.contains("offersVideoTurnOff(call)"))
        assertTrue(banner.contains("onTurnOffVideoForCall(call.callId)"))
        assertTrue(banner.contains("supportMessage = videoSupportMessage"))
    }

    @Test
    fun turnOffChecksTheSaveAndTellsTheUser() {
        val turnOff = source("service/UnifiedCallCoordinator.kt")
            .substringAfter("fun turnOffVideoForCall").substringBefore("fun supportMessageForCall")
        assertTrue(turnOff.contains("!sipAccountRepository.saveAccount("))
        val activity = source("ui/incall/InCallActivity.kt")
        assertTrue(activity.contains("R.string.sip_video_turned_off"))
        assertTrue(activity.contains("R.string.sip_video_turn_off_failed"))
        assertTrue(activity.contains("remember(primary.callId, primary.videoRefusal)"))
    }

    @Test
    fun videoButtonsNameTheirTarget() {
        assertTrue(source("ui/RecentsTab.kt").contains("contentDescription = videoLabel"))
        assertTrue(source("ui/contacts/ContactCardSheet.kt").contains("contentDescription = videoLabel"))
    }

    private fun upgradeFailed(reason: String) = SipCallTransitions.videoUpgradeFailed(
        UnifiedCallInfo(
            callId = "c1",
            transportType = CallTransportType.SIP,
            lineId = CallLineId.Sip("sip-1"),
            lineLabel = "L",
            remoteNumber = "+15550100",
            remoteName = "Bob",
            isIncoming = false,
            phase = CallPhase.ACTIVE,
            videoEnabled = true,
        ),
        "c1",
        reason = reason,
    )!!

    @Test
    fun turnOffIsOfferedOnlyForARealRefusal() {
        for (reason in listOf(
            "SIP 488 Not Acceptable Here", "SIP 415 Unsupported Media Type",
            "SIP 606 Not Acceptable", VIDEO_ANSWER_PORT_ZERO_REASON,
        )) {
            assertTrue(reason, offersVideoTurnOff(upgradeFailed(reason)))
        }
        for (reason in listOf(
            "SIP 408 Request Timeout", "SIP 500 Server Error", "SIP 503 Service Unavailable",
            "video upgrade could not be sent", "video update failed (native error -1)", "Call ended",
        )) {
            assertFalse(reason, offersVideoTurnOff(upgradeFailed(reason)))
        }
        assertEquals("606 Not Acceptable", upgradeFailed("SIP 606 Not Acceptable").videoRefusal)
    }
}
