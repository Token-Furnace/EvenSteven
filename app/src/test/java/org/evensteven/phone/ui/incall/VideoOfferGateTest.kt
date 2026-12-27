package org.evensteven.phone.ui.incall

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #1262/#750 Part B: the in-call video surfaces read the INVITE-pinned
 * verdicts first, plus the account's persisted videoEnabled read (#1312
 * split-source-of-truth). The gate is false — video offers absent, the
 * button must not exist — when the account's video permission was pinned
 * off at INVITE, the account persisted videoEnabled=false after a refused
 * video invite, or the line was pinned audio-only; a clear verdict shows
 * the offer, and pinned false wins over any live domain edit.
 */
class VideoOfferGateTest {

    private fun call(videoEnabled: Boolean, pinnedAudioOnly: Boolean?): UnifiedCallInfo = UnifiedCallInfo(
        callId = "c1",
        transportType = CallTransportType.SIP,
        lineId = null,
        lineLabel = "line",
        remoteNumber = "600",
        remoteName = "Echo",
        isIncoming = true,
        phase = CallPhase.INCOMING,
        incomingVideoOffer = true,
        videoEnabled = videoEnabled,
        pinnedAudioOnlyProvider = pinnedAudioOnly
    )

    @Test
    fun videoOff_pinnedNull_hidesVideoOffer() {
        assertFalse(InCallLogic.videoOfferAllowed(call(videoEnabled = false, pinnedAudioOnly = null)))
    }

    @Test
    fun videoOff_pinnedFalse_hidesVideoOffer() {
        assertFalse(InCallLogic.videoOfferAllowed(call(videoEnabled = false, pinnedAudioOnly = false)))
    }

    @Test
    fun videoOff_pinnedTrue_hidesVideoOffer() {
        assertFalse(InCallLogic.videoOfferAllowed(call(videoEnabled = false, pinnedAudioOnly = true)))
    }

    @Test
    fun audioOnlyPinned_hidesVideoOfferEvenWithPermission() {
        assertFalse(InCallLogic.videoOfferAllowed(call(videoEnabled = true, pinnedAudioOnly = true)))
    }

    @Test
    fun clearVerdict_showsVideoOffer() {
        assertTrue(InCallLogic.videoOfferAllowed(call(videoEnabled = true, pinnedAudioOnly = null)))
    }

    @Test
    fun pinnedFalse_winsOverLiveDomainEdit_showsVideoOffer() {
        assertTrue(InCallLogic.videoOfferAllowed(call(videoEnabled = true, pinnedAudioOnly = false)))
    }

    @Test
    fun nullPin_audioOnlyLiveDomain_hidesVideoOffer() {
        // Outgoing calls and the legacy no-snapshot path carry no pin: the live
        // domain read must hide video offers on an audio-only line.
        assertFalse(
            InCallLogic.videoOfferAllowed(call(videoEnabled = true, pinnedAudioOnly = null), audioOnlyDomain = { true })
        )
    }

    @Test
    fun nullPin_capableLiveDomain_showsVideoOffer() {
        assertTrue(
            InCallLogic.videoOfferAllowed(call(videoEnabled = true, pinnedAudioOnly = null), audioOnlyDomain = { false })
        )
    }

    @Test
    fun pinnedFalse_ignoresLiveAudioOnlyDomain_showsVideoOffer() {
        assertTrue(
            InCallLogic.videoOfferAllowed(call(videoEnabled = true, pinnedAudioOnly = false), audioOnlyDomain = { true })
        )
    }

    @Test
    fun pinnedTrue_ignoresLiveCapableDomain_hidesVideoOffer() {
        assertFalse(
            InCallLogic.videoOfferAllowed(call(videoEnabled = true, pinnedAudioOnly = true), audioOnlyDomain = { false })
        )
    }

    @Test
    fun nullCall_hidesVideoOffer() {
        assertFalse(InCallLogic.videoOfferAllowed(null))
    }

    @Test
    fun hiddenVideoTileRow_keepsGeometryPlaceholder() {
        // Planner change (3): when the video tile is absent the row keeps its
        // geometry; the tile is weight(1f) so the placeholder matches that flex.
        val screen = listOf(
            java.io.File("src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt"),
            java.io.File("app/src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt")
        ).first { it.exists() }.readText()
        assertTrue(screen.contains("Spacer(Modifier.weight(1f))"))
        assertTrue(
            screen.substringAfter("if (videoTileAllowed) {").substringBefore("if (InCallLogic.shouldShowSwitchCameraTile(call))")
                .contains("Spacer(Modifier.weight(1f))")
        )
    }

    @Test
    fun incallActivity_wiresPinnedGateIntoScreenFlags() {
        val source = listOf(
            java.io.File("src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt"),
            java.io.File("app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt")
        ).first { it.exists() }.readText()
        assertTrue(source.contains("InCallLogic.videoOfferAllowed("))
        assertTrue(source.contains("InCallLogic.videoOfferAllowed(\n                        primary,"))
        assertTrue(source.contains("audioOnlyDomain = {"))
        assertTrue(source.contains("accountVideoLive = {"))
        assertTrue(source.contains("id?.let(app.sipAccountRepository::getAccount)?.videoEnabled ?: true"))
        assertTrue(source.contains("SipCallTransitions::isAudioOnlyProviderDomain"))
        assertTrue(source.contains("val videoTileAllowed = primary.localVideoEnabled || pinnedCanVideo"))
        assertTrue(source.contains("answerVideoAllowed = pinnedCanVideo"))
        // Turning video OFF stays available while local video is on, incapable line or not.
        assertTrue(source.contains("upgradeAcceptAllowed = pinnedCanVideo"))
    }

    @Test
    fun incallScreen_answerVideoButtonGatedByFlag() {
        // #1312 split-source-of-truth: the Answer-with-video button exists only
        // when the account read allows video; the gate flag is in its condition.
        val screen = listOf(
            java.io.File("src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt"),
            java.io.File("app/src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt")
        ).first { it.exists() }.readText()
        assertTrue(screen.contains("call.incomingVideoOffer && answerVideoAllowed"))
        val button = screen.substringAfter("call.incomingVideoOffer && answerVideoAllowed")
            .substringBefore("Icon(Icons.Rounded.Videocam")
        assertTrue(button.contains("incall_answer_video_button"))
        assertTrue(screen.contains("R.string.answer_with_video"))
    }

    @Test
    fun incallScreen_videoTileGatedByFlag() {
        val screen = listOf(
            java.io.File("src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt"),
            java.io.File("app/src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt")
        ).first { it.exists() }.readText()
        val tile = screen.substringAfter("if (videoTileAllowed) {")
            .substringBefore("} else {")
        assertTrue(tile.contains("incall_video"))
        assertTrue(tile.contains("R.string.video"))
        assertTrue(tile.contains("onToggleVideo()"))
    }
}
