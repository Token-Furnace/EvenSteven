package org.evensteven.phone.ui.incall

import org.evensteven.phone.appseam.AppSeamEvenStevenEventSink
import android.graphics.Bitmap
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.evensteven.phone.R
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.data.callerLabelKey
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallProtection
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.ConferenceLeg
import org.evensteven.phone.model.ScamCallCheckVerdict
import org.evensteven.phone.model.SecondaryCallInfo
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionPlan
import org.evensteven.phone.model.CaptionSegment
import org.evensteven.phone.model.CaptionsState
import org.evensteven.phone.model.LiveCaptions
import org.evensteven.phone.model.NearCaptions
import org.evensteven.phone.telecom.PersonalLabels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test

/**
 * #1083: on a small window with a large font, hang up (and Answer/Decline
 * while ringing) stay fully on screen and tappable.
 */
class InCallSmallScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val portrait = DpSize(320.dp, 480.dp)
    private val landscape = DpSize(533.dp, 320.dp)
    private var pressed = ""
    private val opened = mutableListOf<String>()
    private var spare = 0
    private val normal = DpSize(411.dp, 700.dp)
    private val sampleTranscript = LiveCaptions(
        callKey = "call-1",
        state = CaptionsState.LIVE,
        segments = (1L..8L).map {
            CaptionSegment(
                seq = it,
                direction = if (it % 2 == 0L) CaptionDirection.NEAR else CaptionDirection.FAR,
                kind = CaptionKind.FINAL,
                text = "Sample transcript line number $it of this call",
                tMs = it
            )
        },
        partials = emptyMap()
    )

    private fun transcriptKeepsControls(name: String, size: DpSize) {
        show(size, CallPhase.ACTIVE, transcript = true)
        capture(name)
        composeRule.onNodeWithTag("incall_captions_region").assertExists()
        composeRule.onNodeWithTag("incall_captions_list").assertHeightIsAtLeast(48.dp)
        // #50: at fontScale 2 on a small window the fixed security banner leaves the
        // transcript below the fold; the info area scrolls to it (its designed escape).
        composeRule.onNodeWithTag("incall_captions_region").performScrollTo()
        composeRule.onNodeWithTag("incall_captions_list").assertIsDisplayed()
        // The newest words are in view, so nothing covers them (last line taller than the list).
        composeRule.onNodeWithTag("incall_captions_jump").assertDoesNotExist()
        val window = composeRule.onNodeWithTag("window").getUnclippedBoundsInRoot()
        val text = composeRule.onNodeWithTag("incall_captions_region").getUnclippedBoundsInRoot()
        val hangUp = composeRule.onNodeWithTag("incall_hangup_button").getUnclippedBoundsInRoot()
        assertTrue(
            "transcript $text runs into the controls $hangUp",
            minOf(text.bottom, window.bottom) <= hangUp.top,
        )
        composeRule.onNodeWithTag("incall_audio_route").assertIsDisplayed()
        assertPressable("incall_hangup_button", "hangup", 60)
    }

    @Test fun transcriptSmall() = transcriptKeepsControls("transcript_small", portrait)
    /** #833: a tall window has room for both the transcript and the failure banner (156 dp at this font). */
    @Test fun transcriptTallReportsSpareHeight() {
        show(DpSize(411.dp, 1000.dp), CallPhase.ACTIVE, transcript = true)
        composeRule.runOnIdle { assertTrue("spare $spare px", spare >= 156 * 1.5f) }
    }
    @Test fun transcriptNormal() = transcriptKeepsControls("transcript_normal", normal)

    private fun show(
        size: DpSize,
        phase: CallPhase,
        keypad: Boolean = false,
        transcript: Boolean = false,
        fontScale: Float = 2f,
        secondary: SecondaryCallInfo? = null,
        captionPlan: CaptionPlan? = null,
        waiting: () -> SecondaryCallInfo? = { secondary },
        change: (UnifiedCallInfo) -> UnifiedCallInfo = { it }
    ) {
        // A window wider or taller than the test screen is clipped, and clipped nodes count as not
        // displayed; a smaller density keeps the same dp layout and fits it.
        val screen = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics
        val density = minOf(1.5f, screen.widthPixels / size.width.value, screen.heightPixels / size.height.value)
        composeRule.setContent {
            SimulatedWindow(size, Density(density, fontScale = fontScale)) {
                MaterialTheme {
                    // The device's own bar insets are fixed pixels wherever the window sits;
                    // give every device the same 24 dp status bar instead.
                    Box(
                        Modifier.requiredSize(size.width, size.height).testTag("window")
                            .consumeWindowInsets(WindowInsets.systemBars).padding(top = 24.dp)
                    ) {
                        PixelInCallScreen(
                            eventsSink = AppSeamEvenStevenEventSink,
                            call = change(UnifiedCallInfo(
                                callId = "call-1",
                                transportType = CallTransportType.SIP,
                                lineId = null,
                                lineLabel = "Office line with a long name",
                                remoteNumber = "+15550100",
                                remoteName = "Alexandra Longname-Featherstonehaugh",
                                isIncoming = phase == CallPhase.INCOMING,
                                phase = phase,
                                audioRoute = AudioRoute.EARPIECE,
                                availableRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER),
                                incomingVideoOffer = phase == CallPhase.INCOMING,
                                zrtpSasToken = "abcd"
                            )),
                            captions = if (transcript) sampleTranscript else null,
                            captionPlan = captionPlan,
                            secondary = waiting(),
                            isOled = false,
                            showKeypad = keypad,
                            onToggleKeypad = {},
                            onOpenSpamPage = { opened.add(it) },
                            onAnswer = { pressed = "answer" },
                            onAnswerVideo = { pressed = "video" },
                            onDecline = { pressed = "decline" },
                            onHangup = { pressed = "hangup" },
                            onToggleMute = {},
                            onToggleHold = {},
                            onToggleVideo = {},
                            onRespondVideoUpgrade = { _ -> },
                            onSwitchCamera = {},
                            onBindVideoWindows = { _, _ -> },
                            onVerifyZrtp = { _ -> },
                            onLoadSipCallStats = { null },
                            onSwap = { pressed = "swap" },
                            onEndParticipant = { pressed = "end $it" },
                            onMerge = {},
                            onSelectAudioRoute = { _ -> },
                            dtmfTyped = "",
                            onDtmfDigit = {},
                            presentationAllowsName = true,
                            onSpareHeight = { spare = it }
                        )
                    }
                }
            }
        }
    }

    /** Everything above a transcript stays reachable on a landscape phone: scroll, then tap. */
    @Test fun transcriptLandscapeConferenceCanEndEachParticipant() {
        show(DpSize(740.dp, 360.dp), CallPhase.ACTIVE, transcript = true, fontScale = 1f) { call ->
            call.copy(
                isConference = true,
                conferenceLegs = listOf("call-1", "call-2", "call-3").map { ConferenceLeg(callId = it) }
            )
        }
        capture("transcript_conference_landscape")
        val ends = composeRule.onAllNodes(hasText(text(R.string.hangup)) and hasClickAction())
        ends.assertCountEquals(3)
        ends[2].performScrollTo().assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals("end call-3", pressed) }
        composeRule.onNodeWithTag("incall_captions_list").performScrollTo().assertIsDisplayed()
        assertPressable("incall_hangup_button", "hangup", 60)
    }

    /** The slow-phone question (#834) scrolls above the controls and never moves hang up. */
    private fun slowPhoneQuestionKeepsHangUp(name: String, size: DpSize) {
        show(
            size, CallPhase.ACTIVE, transcript = true,
            captionPlan = CaptionPlan(far = true, near = NearCaptions.NONE, ask = true)
        )
        capture(name)
        composeRule.onNodeWithTag("incall_captions_region").assertDoesNotExist()
        // #50: at fontScale 2 in landscape the fixed security banner leaves the card
        // below the fold. performScrollTo on the card hangs (its inner verticalScroll
        // nested in the outer one never completes), so assert existence here and let
        // production's auto-scroll own visibility; clearance is still asserted below.
        composeRule.onNodeWithTag("incall_slow_captions").assertExists()
        val window = composeRule.onNodeWithTag("window").getUnclippedBoundsInRoot()
        val card = composeRule.onNodeWithTag("incall_slow_captions").getUnclippedBoundsInRoot()
        val hangUp = composeRule.onNodeWithTag("incall_hangup_button").getUnclippedBoundsInRoot()
        assertTrue(
            "question $card runs into the controls $hangUp",
            minOf(card.bottom, window.bottom) <= hangUp.top,
        )
        listOf("later", "other", "off", "dismiss").forEach {
            composeRule.onNodeWithTag("incall_slow_captions_$it").assertExists()
        }
        assertPressable("incall_hangup_button", "hangup", 60)
    }

    @Test fun slowPhoneQuestionSmallPortrait() = slowPhoneQuestionKeepsHangUp("slow_question_portrait", portrait)
    @Test fun slowPhoneQuestionSmallLandscape() = slowPhoneQuestionKeepsHangUp("slow_question_landscape", landscape)
    @Test fun slowPhoneQuestionNormal() = slowPhoneQuestionKeepsHangUp("slow_question_normal", normal)

    /** A held second call on a landscape phone: Swap, Hold and Video are reachable. */
    @Test fun secondCallLandscapeKeepsSwapAndTiles() {
        show(
            DpSize(740.dp, 360.dp), CallPhase.ACTIVE, fontScale = 1f,
            secondary = SecondaryCallInfo(
                callId = "call-2",
                transportType = CallTransportType.SIP,
                remoteName = "Second",
                remoteNumber = "+15550101",
                phase = CallPhase.ON_HOLD,
                lineLabel = "Office"
            )
        )
        capture("second_call_landscape")
        listOf("incall_hold", "incall_video").forEach {
            composeRule.onNodeWithTag(it).performScrollTo().assertIsDisplayed()
        }
        composeRule.onNodeWithText(text(R.string.swap)).performScrollTo().performClick()
        composeRule.runOnIdle { assertEquals("swap", pressed) }
        assertPressable("incall_hangup_button", "hangup", 60)
    }

    /**
     * The picture lies under the call info; a tap there must bring the hidden controls back.
     * Since PR #1084 a video call shows the full-screen VideoCallScreen instead of the
     * voice deck, so the hidden state is the faded bar (incall_mute gone), not the
     * voice-only incall_controls_hidden marker.
     */
    @Test fun tapOnVideoBringsControlsBack() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeFalse(context.getSystemService(AccessibilityManager::class.java).isEnabled)
        show(normal, CallPhase.ACTIVE, fontScale = 1f) {
            it.copy(localVideoEnabled = true, remoteVideoEnabled = true)
        }
        composeRule.mainClock.advanceTimeBy(10_000)
        composeRule.onNodeWithTag("incall_mute").assertDoesNotExist()
        composeRule.onNodeWithTag("window").performTouchInput { click(center) }
        composeRule.onNodeWithTag("incall_mute").assertIsDisplayed()
        composeRule.onNodeWithTag("incall_audio_route").assertIsDisplayed()
    }

    private fun text(id: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)

    private fun assertPressable(tag: String, expected: String, minHeightDp: Int) {
        val window = composeRule.onNodeWithTag("window").getUnclippedBoundsInRoot()
        val node = composeRule.onNodeWithTag(tag)
        node.assertHeightIsAtLeast(minHeightDp.dp)
        val b = node.getUnclippedBoundsInRoot()
        assertTrue(
            "$tag $b outside the window $window",
            b.left >= window.left && b.top >= window.top &&
                b.right <= window.right && b.bottom <= window.bottom
        )
        node.performClick()
        composeRule.runOnIdle { assertEquals(expected, pressed) }
    }

    private fun capture(name: String) {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null)
        File(dir, "$name.png").outputStream().use {
            composeRule.onNodeWithTag("window").captureToImage().asAndroidBitmap()
                .compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    /** #37: number and personal label of a saved contact never push Answer or Decline off a low screen. */
    private fun labelledContactKeepsAnswerAndDecline(name: String, size: DpSize, fontScale: Float) {
        val before = PersonalLabels.all.value
        PersonalLabels.publish(mapOf(callerLabelKey("+15550100") to "Spam"))
        try {
            show(size, CallPhase.INCOMING, fontScale = fontScale) { it.copy(nameSource = CallerNameSource.CONTACT) }
            capture(name)
            // Only the compact landscape layout draws the number in the label line.
            composeRule.onNodeWithTag("call_labelled_number").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithTag("call_personal_label").performScrollTo().assertIsDisplayed()
            assertPressable("incall_decline_button", "decline", 48)
            assertPressable("incall_answer_button", "answer", 48)
        } finally {
            PersonalLabels.publish(before)
        }
    }

    @Test fun labelledContactRingsLandscapeSmall() =
        labelledContactKeepsAnswerAndDecline("label_incoming_landscape_small", landscape, 2f)
    @Test fun labelledContactRingsLandscapePhone() =
        labelledContactKeepsAnswerAndDecline("label_incoming_landscape_phone", DpSize(740.dp, 360.dp), 1f)

    private fun hangUpStays(name: String, size: DpSize, phase: CallPhase, keypad: Boolean = false) {
        show(size, phase, keypad)
        capture(name)
        assertPressable("incall_hangup_button", "hangup", 60)
    }

    private fun bounds(tag: String) =
        composeRule.onNodeWithTag(tag).assertIsDisplayed().getUnclippedBoundsInRoot()

    private fun checkEdges(tag: String, expected: String, page: String) {
        val node = composeRule.onNodeWithTag(tag)
        node.assertHeightIsAtLeast(48.dp)
        for (edge in 0..4) {
            val count = opened.size
            pressed = ""
            node.performTouchInput {
                click(when (edge) {
                    0 -> Offset(center.x, 1f)
                    1 -> Offset(center.x, height - 2f)
                    2 -> Offset(1f, center.y)
                    3 -> Offset(width - 2f, center.y)
                    else -> center
                })
            }
            composeRule.runOnIdle {
                assertEquals("$tag edge $edge", expected, pressed)
                if (expected.isEmpty()) {
                    assertEquals(count + 1, opened.size)
                    assertEquals(page, opened.last())
                } else {
                    assertEquals(count, opened.size)
                }
            }
        }
    }

    private fun lateWarning(name: String, size: DpSize, scale: Float) {
        val online = mutableStateOf<ScamCallCheckVerdict?>(null)
        val list = mutableStateOf<String?>(null)
        show(size, CallPhase.INCOMING, fontScale = scale) {
            it.copy(
                transportType = CallTransportType.CELLULAR, lineLabel = "Personal",
                incomingVideoOffer = false, remoteNumber = "+12025550143",
                remoteName = "", sentName = "J Smith", scamVerdict = online.value, spamListName = list.value
            )
        }
        val buttons = listOf("incall_decline_button", "incall_answer_button")
        val before = buttons.map(::bounds)
        composeRule.onNodeWithTag("scam_check_attribution").assertDoesNotExist()
        val page = "https://scamcallcheck.com/number/12025550143"
        composeRule.runOnIdle { online.value = ScamCallCheckVerdict("suspicious", 27, page) }
        val headline = bounds("scam_check_headline")
        val reports = bounds("scam_check_reports")
        val credit = bounds("scam_check_attribution")
        assertTrue(headline.bottom <= reports.top)
        assertTrue(credit.bottom + 7.dp <= before.first().top)
        assertEquals(before, buttons.map(::bounds))
        composeRule.onNodeWithText("27 community reports").assertExists()
        val number = composeRule.onNodeWithText("+12025550143")
        val sent = composeRule.onNodeWithText("Caller ID name: J Smith")
        assertTrue(reports.bottom <= number.getUnclippedBoundsInRoot().top)
        assertTrue(number.getUnclippedBoundsInRoot().bottom <= sent.getUnclippedBoundsInRoot().top)
        capture("online_$name")
        assertTrue(opened.isEmpty())
        repeat(2) {
            checkEdges("scam_check_attribution", "", page)
            checkEdges(buttons.first(), "decline", page)
            checkEdges(buttons.last(), "answer", page)
        }
        sent.performScrollTo().assertIsDisplayed()
        assertEquals(before, buttons.map(::bounds))

        composeRule.runOnIdle { online.value = ScamCallCheckVerdict("suspicious", 1) }
        composeRule.onNodeWithText("1 community report").performScrollTo().assertIsDisplayed()
        composeRule.runOnIdle { list.value = "Example" }
        composeRule.onNodeWithText("Possible spam: on the list Example").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("scam_check_headline").assertDoesNotExist()
        composeRule.onNodeWithTag("scam_check_reports").assertDoesNotExist()
        composeRule.onNodeWithTag("scam_check_attribution").assertDoesNotExist()
        assertEquals(before, buttons.map(::bounds))
        capture("list_$name")
        assertPressable("incall_decline_button", "decline", 48)
        assertPressable("incall_answer_button", "answer", 48)
    }

    @Test fun warningPortrait() = lateWarning("portrait", normal, 1f)
    @Test fun warningLandscape() = lateWarning("landscape", landscape, 1f)
    @Test fun warningLargestFont() = lateWarning("large", portrait, 2f)
    @Test fun warningLandscapeLargestFont() = lateWarning("landscape_large", landscape, 2f)

    @Test fun warningOnWaitingSimKeepsBothButtons() {
        val warning = mutableStateOf(false)
        show(normal, CallPhase.ACTIVE, fontScale = 1f, waiting = {
            SecondaryCallInfo(
                callId = "waiting", transportType = CallTransportType.CELLULAR,
                remoteNumber = "+12025550143", remoteName = "", phase = CallPhase.INCOMING,
                lineLabel = "Personal", possibleSpam = warning.value
            )
        })
        val buttons = listOf(InCallTags.CALL_WAITING_DECLINE, InCallTags.CALL_WAITING_ANSWER)
        val before = buttons.map(::bounds)
        composeRule.onNodeWithTag("waiting_spam_warning").assertDoesNotExist()
        composeRule.runOnIdle { warning.value = true }
        bounds("waiting_spam_warning")
        assertEquals(before, buttons.map(::bounds))
        capture("waiting_sim")
    }

    private fun ringingButtonsStay(name: String, size: DpSize) {
        show(size, CallPhase.INCOMING)
        capture(name)
        assertPressable("incall_decline_button", "decline", 48)
        assertPressable("incall_answer_button", "answer", 48)
        assertPressable("incall_answer_video_button", "video", 48)
    }

    @Test fun activeSmallPortrait() = hangUpStays("active_portrait", portrait, CallPhase.ACTIVE)
    @Test fun activeSmallLandscape() = hangUpStays("active_landscape", landscape, CallPhase.ACTIVE)
    @Test fun heldSmallPortrait() = hangUpStays("held_portrait", portrait, CallPhase.ON_HOLD)
    @Test fun heldSmallLandscape() = hangUpStays("held_landscape", landscape, CallPhase.ON_HOLD)
    @Test fun keypadSmallPortrait() {
        hangUpStays("keypad_portrait", portrait, CallPhase.ACTIVE, keypad = true)
        composeRule.onNodeWithTag("incall_dtmf_key_hash").performScrollTo().assertIsDisplayed()
        val key = composeRule.onNodeWithTag("incall_dtmf_key_hash").fetchSemanticsNode()
        val shown = key.boundsInRoot.height / key.size.height
        assertTrue("only $shown of the # key fits above the controls", shown > 0.9f)
    }
    @Test fun keypadSmallLandscape() = hangUpStays("keypad_landscape", landscape, CallPhase.ACTIVE, keypad = true)
    @Test fun connectingSmallPortrait() = hangUpStays("connecting_portrait", portrait, CallPhase.CONNECTING)
    @Test fun ringingSmallPortrait() = ringingButtonsStay("ringing_portrait", portrait)
    @Test fun ringingSmallLandscape() = ringingButtonsStay("ringing_landscape", landscape)

    // #50: the security banner. Every test above runs with the red banner showing
    // too, because an unknown call counts as unencrypted.

    private fun secureLine(call: UnifiedCallInfo) = call.copy(signalingEncrypted = true)

    @Test fun plainSipWarnsWhileItRings() {
        show(portrait, CallPhase.INCOMING)
        capture("banner_plain_sip_ringing")
        composeRule.onNodeWithText(text(R.string.unencrypted_call_title)).assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.unencrypted_call_sip_and_audio)).assertIsDisplayed()
    }

    // #50: before the answer nothing is being checked, so CHECKING renders no
    // node at all (no checking_security line, no red banner) while unanswered.
    private fun secureLineChecksNothing(name: String, phase: CallPhase) {
        show(normal, phase, fontScale = 1f, change = ::secureLine)
        capture(name)
        composeRule.onNodeWithTag("checking_security").assertDoesNotExist()
        composeRule.onNodeWithTag("unencrypted_call_banner").assertDoesNotExist()
        composeRule.onNodeWithText(text(R.string.unencrypted_call_title)).assertDoesNotExist()
    }

    @Test fun secureLineChecksNothingWhileItRings() = secureLineChecksNothing("banner_checking_incoming", CallPhase.INCOMING)
    @Test fun secureLineChecksNothingWhileDialling() = secureLineChecksNothing("banner_checking_dialling", CallPhase.DIALING)

    @Test fun plainAudioOnASecureLineWarns() {
        show(normal, CallPhase.ACTIVE, fontScale = 1f, change = ::secureLine)
        capture("banner_plain_audio")
        composeRule.onNodeWithText(text(R.string.unencrypted_call_title)).assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.unencrypted_call_audio)).assertIsDisplayed()
    }

    @Test fun protectedCallHasNoBanner() {
        show(normal, CallPhase.ACTIVE, fontScale = 1f) {
            secureLine(it).copy(mediaEncryption = SipMediaEncryption.SRTP)
        }
        capture("banner_none_protected")
        composeRule.onNodeWithTag("unencrypted_call_banner").assertDoesNotExist()
        composeRule.onNodeWithTag("checking_security").assertDoesNotExist()
    }

    @Test fun simCallHasNoBanner() {
        show(normal, CallPhase.ACTIVE, fontScale = 1f) { it.copy(transportType = CallTransportType.CELLULAR) }
        capture("banner_none_sim")
        composeRule.onNodeWithTag("unencrypted_call_banner").assertDoesNotExist()
    }

    @Test fun mergedCallWarnsForTheOtherLeg() {
        show(normal, CallPhase.ACTIVE, fontScale = 1f) {
            secureLine(it).copy(
                mediaEncryption = SipMediaEncryption.SRTP,
                isConference = true,
                conferenceLegs = listOf(ConferenceLeg("call-1"), ConferenceLeg("call-2")),
                mergedLegProtection = CallProtection.CALL_UNENCRYPTED,
            )
        }
        capture("banner_merged")
        composeRule.onNodeWithTag("unencrypted_call_banner").assertIsDisplayed()
    }
}
