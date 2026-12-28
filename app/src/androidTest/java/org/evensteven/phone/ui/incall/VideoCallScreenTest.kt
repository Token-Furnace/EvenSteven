package org.evensteven.phone.ui.incall

import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.evensteven.phone.R
import org.evensteven.phone.appseam.AppSeamEvenStevenEventSink
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionSegment
import org.evensteven.phone.model.CaptionsState
import org.evensteven.phone.model.LiveCaptions
import org.evensteven.phone.model.LocalHoldState
import org.evensteven.phone.model.SecondaryCallInfo
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * The video call screen with a painted stand-in for both cameras. With the
 * instrumentation argument `shots` every test also leaves a PNG in the app's
 * external files folder.
 */
class VideoCallScreenTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var call by mutableStateOf(
        UnifiedCallInfo(
            callId = "call-1",
            transportType = CallTransportType.SIP,
            lineId = null,
            lineLabel = "Home line",
            remoteNumber = "+15550100",
            remoteName = "Alice Example",
            isIncoming = false,
            phase = CallPhase.ACTIVE,
            audioRoute = AudioRoute.SPEAKER,
            availableRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER, AudioRoute.BLUETOOTH),
            localVideoEnabled = true,
            remoteVideoEnabled = true,
            canSwitchCamera = true
        )
    )
    private var keypad by mutableStateOf(false)
    private var hangups = 0
    private val views = arrayOfNulls<TextureView>(2)

    // Rotation-offer test seam: a fixed offer state (null = no offer), the
    // taps it received, and the pure machine transitions the callbacks apply.
    private var offerState by mutableStateOf<RotateOfferState?>(null)
    private var rotateButtonTaps = 0
    private var rotateYesTaps = 0
    private var rotateNoTaps = 0

    private fun buttonOffer(buttonSinceMs: Long = 0L) = RotateOfferState(
        shown = VideoShownOrientation.PORTRAIT,
        phase = RotateOfferPhase.BUTTON,
        physical = VideoShownOrientation.REVERSE_LANDSCAPE,
        buttonSinceMs = buttonSinceMs,
    )

    private fun popupOffer(popupSinceMs: Long = 0L) = RotateOfferState(
        shown = VideoShownOrientation.PORTRAIT,
        phase = RotateOfferPhase.POPUP,
        physical = VideoShownOrientation.REVERSE_LANDSCAPE,
        popupSinceMs = popupSinceMs,
    )

    private val captions = LiveCaptions(
        callKey = "call-1",
        state = CaptionsState.LIVE,
        segments = listOf(
            CaptionSegment(1, CaptionDirection.NEAR, CaptionKind.FINAL, "Can you see me now?", 1),
            CaptionSegment(2, CaptionDirection.FAR, CaptionKind.FINAL, "Yes, the picture is very clear, and I can see the garden behind you.", 2)
        ),
        partials = emptyMap()
    )

    private val second = SecondaryCallInfo(
        callId = "call-2", transportType = CallTransportType.SIP, remoteName = "Bob Example",
        remoteNumber = "+15550101", phase = CallPhase.ON_HOLD, lineLabel = "Home line"
    )

    private fun show(
        aid: Boolean, landscape: Boolean = false, font: Float = 1f, captions: LiveCaptions? = null,
        secondary: SecondaryCallInfo? = null, width: Dp = Dp.Unspecified,
        height: Dp = Dp.Unspecified, offer: RotateOfferState? = null,
    ) {
        offerState = offer
        if (landscape) {
            rule.runOnUiThread { rule.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            rule.waitUntil(10_000) { rule.activity.resources.configuration.run { screenWidthDp > screenHeightDp } }
        }
        rule.runOnUiThread { rule.activity.enableEdgeToEdge() }
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, font)) {
                MaterialTheme(darkColorScheme()) {
                    Box(Modifier.width(width).height(height)) { PixelInCallScreen(
                        call = call, secondary = secondary, isOled = false, showKeypad = keypad,
                        onToggleKeypad = { keypad = !keypad }, onAnswer = {}, onAnswerVideo = {}, onDecline = {},
                        eventsSink = AppSeamEvenStevenEventSink,
                        onHangup = { hangups++ }, onToggleMute = { call = call.copy(isMuted = !call.isMuted) },
                        onToggleHold = {}, onToggleVideo = {}, onRespondVideoUpgrade = {}, onSwitchCamera = {},
                        onBindVideoWindows = { r, p -> views[0] = r as? TextureView; views[1] = p as? TextureView },
                        onVerifyZrtp = {}, onLoadSipCallStats = { null }, onSwap = {}, onMerge = {},
                        onSelectAudioRoute = {}, dtmfTyped = "", onDtmfDigit = {}, presentationAllowsName = true,
                        captions = captions,
                        accessibilityAidOverride = aid,
                        rotateOfferOverride = offerState,
                        onRotateButtonTap = {
                            rotateButtonTaps++
                            offerState?.let { offerState = VideoRotateLogic.onButtonTap(it) }
                        },
                        onRotateYes = {
                            rotateYesTaps++
                            offerState?.let { offerState = VideoRotateLogic.onYes(it) }
                        },
                        onRotateNo = {
                            rotateNoTaps++
                            offerState?.let { offerState = VideoRotateLogic.onNo(it) }
                        },
                    ) }
                }
            }
        }
        rule.waitForIdle()
    }

    /** The video stage itself; the Video button in the bar has the same description. */
    private fun tapStage() =
        rule.onNode(hasContentDescription("Video") and !hasTestTag("incall_video")).performClick()

    private fun shot(name: String) {
        if (InstrumentationRegistry.getArguments().getString("shots") == null) return
        rule.waitUntil(5_000) { views.filterNotNull().all { it.isAvailable } }
        rule.runOnUiThread { views.forEachIndexed { i, v -> v?.let { paint(it, far = i == 0) } } }
        Thread.sleep(1_500)
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        File(rule.activity.getExternalFilesDir(null), "$name.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    /** A head and shoulders in front of a garden (far) or a wall (self). */
    private fun paint(view: TextureView, far: Boolean) {
        val c: Canvas = view.lockCanvas() ?: return
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        val m = minOf(w, h)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        fun fill(color: Long) = p.apply { this.color = color.toInt() }
        c.drawColor(if (far) Color.rgb(150, 200, 235) else Color.rgb(205, 190, 170))
        if (far) c.drawRect(0f, h * 0.55f, w, h, fill(0xFF6FA35A))
        val cx = w / 2
        val cy = h * 0.42f
        c.drawOval(cx - m * .42f, cy + m * .26f, cx + m * .42f, cy + m * 1.3f, fill(if (far) 0xFF34558B else 0xFF8B3A3A))
        c.drawCircle(cx, cy - m * .05f, m * .27f, fill(0xFF4A3222))
        c.drawOval(cx - m * .21f, cy - m * .22f, cx + m * .21f, cy + m * .3f, fill(0xFFE8B895))
        c.drawCircle(cx - m * .08f, cy, m * .022f, fill(0xFF222222))
        c.drawCircle(cx + m * .08f, cy, m * .022f, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = m * .012f
        c.drawArc(cx - m * .08f, cy + m * .06f, cx + m * .08f, cy + m * .18f, 20f, 140f, false, p)
        view.unlockCanvasAndPost(c)
    }

    private fun gone(tag: String) = rule.onAllNodesWithTag(tag).assertCountEquals(0)

    // The bar needs a real 4 s idle delay plus a 1 s frame-driven exit; on a
    // loaded emulator the exit can lag well past the old 8 s wall-clock budget
    // (three fade tests timed out on a starved emulator while two others
    // observed the same fade fine). 15 s still proves the fade happens.
    private fun waitGone(tag: String) =
        rule.waitUntil(15_000) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() }

    @Test
    fun controlsFadeAndComeBackOnTapWhileEndCallStays() {
        show(aid = false)
        shot("portrait-controls")
        shot("v2-portrait")
        val end = rule.onNodeWithTag("incall_hangup_button").assertIsDisplayed().getBoundsInRoot()
        waitGone("incall_mute")
        gone("incall_video_status")
        gone("incall_audio_route")
        assertEquals(end, rule.onNodeWithTag("incall_hangup_button").assertIsDisplayed().getBoundsInRoot())
        shot("portrait-faded")
        shot("v2-faded")
        rule.onNodeWithContentDescription("Video").performClick()
        rule.onNodeWithTag("incall_mute").assertIsDisplayed()
        rule.onNodeWithTag("incall_audio_route").assertIsDisplayed()
        rule.onNodeWithTag("incall_hangup_button").performClick()
        assertEquals(1, hangups)
    }

    /** #50: a call with no protection known counts as unencrypted, on both screens. */
    private fun unencryptedBannerStays(landscape: Boolean) {
        show(aid = false, landscape = landscape)
        val title = rule.activity.getString(R.string.unencrypted_call_title)
        rule.onNodeWithText(title).assertIsDisplayed()
        rule.onNodeWithText(rule.activity.getString(R.string.unencrypted_call_sip_and_audio)).assertIsDisplayed()
        waitGone("incall_mute")
        rule.onNodeWithText(title).assertIsDisplayed()
        shot(if (landscape) "landscape-unencrypted" else "portrait-unencrypted")
        // Same condition as the voice screen: it goes away only with a protected call.
        call = call.copy(signalingEncrypted = true)
        rule.waitForIdle()
        rule.onNodeWithText(rule.activity.getString(R.string.unencrypted_call_audio)).assertIsDisplayed()
        call = call.copy(mediaEncryption = SipMediaEncryption.SRTP)
        rule.waitForIdle()
        gone("unencrypted_call_banner")
    }

    @Test
    fun unencryptedVideoCallWarnsAndTheWarningDoesNotFade() = unencryptedBannerStays(landscape = false)

    @Test
    fun unencryptedVideoCallWarnsInLandscape() = unencryptedBannerStays(landscape = true)

    @Test
    fun screenReaderKeepsTheControls() {
        show(aid = true)
        Thread.sleep(CONTROLS_AUTO_HIDE_MS + 1_500)
        for (tag in listOf("incall_mute", "incall_audio_route", "incall_video", "incall_video_more", "incall_hangup_button")) {
            rule.onNodeWithTag(tag).assertIsDisplayed().assertHasClickAction()
        }
    }

    @Test
    fun moreHoldsTheRareActionsAndDoesNotFade() {
        show(aid = false)
        gone("incall_hold")
        rule.onNodeWithTag("incall_video_more").performClick()
        Thread.sleep(CONTROLS_AUTO_HIDE_MS + 1_500)
        for (tag in listOf("incall_video_flip", "incall_video_move_self", "incall_hold", "incall_keypad", "incall_stats_button")) {
            rule.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
        }
        shot("portrait-more")
        rule.onNodeWithTag("incall_keypad").performScrollTo().performClick()
        rule.onNodeWithTag("incall_dtmf_key_5").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("incall_hangup_button").assertIsDisplayed()
    }

    @Test
    fun audioRouteOpensThePickerWithBluetooth() {
        show(aid = true)
        rule.onNodeWithTag("incall_audio_route").performClick()
        rule.onNodeWithTag("incall_audio_route_close").assertIsDisplayed()
        shot("portrait-audio-route")
    }

    @Test
    fun selfViewCanBeDraggedToAnotherCorner() {
        show(aid = true)
        val root = rule.onRoot().getBoundsInRoot()
        rule.onNodeWithTag("incall_local_video_pip").performTouchInput {
            swipe(center, center.copy(x = center.x - 3 * width, y = center.y + 4 * height), 400)
        }
        rule.waitForIdle()
        val pip = rule.onNodeWithTag("incall_local_video_pip").getBoundsInRoot()
        assertTrue("$pip", pip.right < root.right / 2 && pip.top > root.bottom / 2)
        assertTrue(pip.bottom <= rule.onNodeWithTag("incall_hangup_button").getBoundsInRoot().top)
    }

    @Test
    fun captionsAreSubtitlesBelowTheFace() {
        show(aid = true, captions = captions)
        shot("portrait-captions")
        val text = rule.onNodeWithTag("incall_video_subtitles").assertIsDisplayed().getBoundsInRoot()
        assertTrue("$text", text.top > rule.onRoot().getBoundsInRoot().bottom * 0.5f)
        assertTrue(text.bottom <= rule.onNodeWithTag("incall_hangup_button").getBoundsInRoot().top)
    }

    @Test
    fun largeFontKeepsEverythingInReach() {
        show(aid = true, font = 2f, captions = captions)
        shot("portrait-font200-captions")
        for (tag in listOf("incall_mute", "incall_audio_route", "incall_video", "incall_video_more", "incall_hangup_button")) {
            rule.onNodeWithTag(tag).assertIsDisplayed()
        }
        rule.onNodeWithTag("incall_video_more").performClick()
        rule.onNodeWithTag("incall_stats_button").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun landscapeKeepsTheBarAtTheEdge() {
        show(aid = false, landscape = true, captions = captions)
        shot("landscape-controls")
        shot("v2-landscape")
        val end = rule.onNodeWithTag("incall_hangup_button").assertIsDisplayed().getBoundsInRoot()
        assertTrue(end.left > rule.onRoot().getBoundsInRoot().right * 0.8f)
        assertTrue(rule.onNodeWithTag("incall_video_subtitles").getBoundsInRoot().right <= end.left)
        waitGone("incall_mute")
        rule.onNodeWithTag("incall_hangup_button").assertIsDisplayed()
        shot("landscape-faded")
    }

    @Test
    fun heldCallShowsNoPictureAndOffersResume() {
        show(aid = false)
        assertNotNull(views[0])
        call = call.copy(phase = CallPhase.ON_HOLD, localHold = LocalHoldState.HELD)
        rule.waitForIdle()
        rule.onNodeWithTag("incall_video_remote_off").assertIsDisplayed()
        rule.onNodeWithTag("incall_hold").assertIsDisplayed()
        assertEquals(null, views[0])
        shot("portrait-held")
        call = call.copy(localHold = LocalHoldState.PENDING_RESUME)
        rule.onNodeWithTag("incall_hold").assertIsDisplayed().assertIsNotEnabled()
    }

    @Test
    fun noticesStandBesideTheLandscapeBar() {
        call = call.copy(incomingVideoOffer = true)
        show(aid = true, landscape = true, secondary = second)
        shot("landscape-second-call")
        val banner = rule.onNodeWithTag("incall_secondary_banner").assertIsDisplayed().getBoundsInRoot()
        assertTrue(banner.right <= rule.onNodeWithTag("incall_mute").getBoundsInRoot().left)
    }

    @Test
    fun selfViewStaysClearOfANotice() {
        show(aid = true, secondary = second)
        shot("portrait-second-call")
        val banner = rule.onNodeWithTag("incall_secondary_banner").getBoundsInRoot()
        assertTrue(rule.onNodeWithTag("incall_local_video_pip").getBoundsInRoot().top >= banner.bottom)
    }

    @Test
    fun narrowWindowKeepsEndCallWhole() {
        show(aid = true, width = 240.dp)
        val end = rule.onNodeWithTag("incall_hangup_button").assertIsDisplayed().getBoundsInRoot()
        assertTrue("$end", end.right - end.left >= 59.dp && end.right <= 240.dp)
        assertTrue(rule.onNodeWithTag("incall_video_more").getBoundsInRoot().right <= end.left)
    }

    @Test
    fun ringingCallKeepsItsProgress() {
        call = call.copy(phase = CallPhase.RINGING, remoteVideoEnabled = false)
        show(aid = false)
        Thread.sleep(CONTROLS_AUTO_HIDE_MS + 1_500)
        rule.onNodeWithTag("incall_video_status").assertIsDisplayed()
        shot("portrait-ringing")
    }

    @Test
    fun zrtpCodeIsShownUntilTheBarFades() {
        call = call.copy(mediaEncryption = SipMediaEncryption.ZRTP, zrtpSasToken = "ab12")
        show(aid = false)
        rule.onNodeWithTag("incall_zrtp_banner").assertIsDisplayed()
        shot("portrait-zrtp")
        waitGone("incall_zrtp_banner")
        call = call.copy(zrtpSasToken = "cd34")
        rule.waitUntil(2_000) { rule.onAllNodesWithTag("incall_zrtp_banner").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun tapAnywhereAfterFadeRestoresControls() {
        show(aid = false)
        waitGone("incall_mute")
        // A tap on the own picture counts as a touch anywhere: the controls
        // come back (and the tap still reaches the picture's own action).
        rule.onNodeWithTag("incall_local_video_pip").performClick()
        rule.onNodeWithTag("incall_mute").assertIsDisplayed()
        rule.onNodeWithTag("incall_video_status").assertIsDisplayed()
        // A tap on empty video while shown only restarts the timer: the
        // controls must not vanish abruptly.
        tapStage()
        Thread.sleep(600)
        rule.onNodeWithTag("incall_mute").assertIsDisplayed()
        // And after fading again, an empty-video tap restores them.
        waitGone("incall_mute")
        tapStage()
        rule.onNodeWithTag("incall_mute").assertIsDisplayed()
    }

    @Test
    fun rotateButtonTapEndsTheOfferAndClearsEndCall() {
        show(aid = true, offer = buttonOffer())
        shot("v2-rotate-button")
        val button = rule.onNodeWithTag("incall_rotate_button").assertIsDisplayed().assertHasClickAction()
            .getBoundsInRoot()
        val end = rule.onNodeWithTag("incall_hangup_button").getBoundsInRoot()
        assertTrue("rotate button $button over End call $end", button.right <= end.left || button.bottom <= end.top)
        assertTrue("rotate button not at least 48dp: $button", button.right - button.left >= 47.dp)
        rule.onNodeWithTag("incall_rotate_button").performClick()
        assertEquals(1, rotateButtonTaps)
        waitGone("incall_rotate_button")
        gone("incall_rotate_popup")
    }

    @Test
    fun rotateButtonSurvivesTheControlsFade() {
        show(aid = false, offer = buttonOffer())
        waitGone("incall_mute")
        // The offer is independent of the bar: it stays while controls fade.
        rule.onNodeWithTag("incall_rotate_button").assertIsDisplayed()
    }

    @Test
    fun rotatePopupYesRotatesAndNoSuppresses() {
        show(aid = true, offer = popupOffer())
        shot("v2-rotate-popup")
        val popup = rule.onNodeWithTag("incall_rotate_popup").assertIsDisplayed().getBoundsInRoot()
        val end = rule.onNodeWithTag("incall_hangup_button").getBoundsInRoot()
        assertTrue("popup $popup covers End call $end", popup.bottom <= end.top || popup.right <= end.left)
        rule.onNodeWithTag("incall_rotate_yes").assertIsDisplayed().assertHasClickAction()
        rule.onNodeWithTag("incall_rotate_no").assertIsDisplayed().assertHasClickAction()
        rule.onNodeWithTag("incall_rotate_yes").performClick()
        assertEquals(1, rotateYesTaps)
        waitGone("incall_rotate_popup")
        assertEquals(RotateOfferPhase.NONE, offerState?.phase)
    }

    @Test
    fun rotatePopupNoEndsTheOfferUntilOrientationChanges() {
        show(aid = true, offer = popupOffer())
        rule.onNodeWithTag("incall_rotate_no").performClick()
        assertEquals(1, rotateNoTaps)
        waitGone("incall_rotate_popup")
        gone("incall_rotate_button")
        assertEquals(VideoShownOrientation.REVERSE_LANDSCAPE, offerState?.suppressed)
    }

    @Test
    fun rotateOfferTimesOutThroughPopupToSuppressed() {
        show(aid = false, offer = buttonOffer(buttonSinceMs = 0L))
        // Five untouched seconds turn the button into the popup...
        val popup = VideoRotateLogic.tick(buttonOffer(0L), VideoRotateLogic.BUTTON_TIMEOUT_MS, accessibilityAid = false)
        assertEquals(RotateOfferPhase.POPUP, popup.phase)
        rule.runOnUiThread { offerState = popup }
        rule.waitForIdle()
        rule.onNodeWithTag("incall_rotate_popup").assertIsDisplayed()
        waitGone("incall_rotate_button")
        // ...and five more seconds dismiss it, suppressed for this orientation.
        val dismissed = VideoRotateLogic.tick(
            popup,
            popup.popupSinceMs + VideoRotateLogic.POPUP_TIMEOUT_MS,
            accessibilityAid = false,
        )
        rule.runOnUiThread { offerState = dismissed }
        waitGone("incall_rotate_popup")
        assertEquals(VideoShownOrientation.REVERSE_LANDSCAPE, offerState?.suppressed)
    }

    @Test
    fun rotateOfferNeverTimesOutWithAccessibility() {
        show(aid = true, offer = buttonOffer(buttonSinceMs = 0L))
        val held = VideoRotateLogic.tick(
            buttonOffer(0L),
            120_000L,
            accessibilityAid = true,
        )
        rule.runOnUiThread { offerState = held }
        rule.waitForIdle()
        rule.onNodeWithTag("incall_rotate_button").assertIsDisplayed()
        gone("incall_rotate_popup")
    }

    @Test
    fun rotatePopupAt200PercentFontStaysClearOfEndCall() {
        show(aid = true, font = 2f, offer = popupOffer())
        val popup = rule.onNodeWithTag("incall_rotate_popup").assertIsDisplayed().getBoundsInRoot()
        val end = rule.onNodeWithTag("incall_hangup_button").getBoundsInRoot()
        assertTrue("popup $popup covers End call $end at 200% font", popup.bottom <= end.top)
        rule.onNodeWithTag("incall_rotate_yes").assertIsDisplayed()
        rule.onNodeWithTag("incall_rotate_no").assertIsDisplayed()
    }

    @Test
    fun landscapeRotatePopupStaysClearOfTheSideBar() {
        show(aid = true, landscape = true, offer = popupOffer())
        shot("v2-landscape-rotate-popup")
        val popup = rule.onNodeWithTag("incall_rotate_popup").assertIsDisplayed().getBoundsInRoot()
        val end = rule.onNodeWithTag("incall_hangup_button").getBoundsInRoot()
        val mute = rule.onNodeWithTag("incall_mute").getBoundsInRoot()
        assertTrue("popup $popup overlaps End call $end", popup.right <= end.left)
        assertTrue("popup $popup overlaps the bar $mute", popup.right <= mute.left)
    }

    /** The smallest window we support with the largest font: nothing may reach End call. */
    @Test
    fun smallWindowAt200PercentFontKeepsEndCallClear() {
        show(aid = true, font = 2f, width = 320.dp, height = 470.dp, captions = captions, offer = popupOffer())
        shot("v2-small-font200-popup")
        val end = rule.onNodeWithTag("incall_hangup_button").assertIsDisplayed().getBoundsInRoot()
        assertTrue("End call $end is cut", end.right - end.left >= 59.dp && end.bottom <= 470.dp && end.right <= 320.dp)
        val popup = rule.onNodeWithTag("incall_rotate_popup").assertIsDisplayed().getBoundsInRoot()
        assertTrue("popup $popup covers End call $end", popup.bottom <= end.top)
        rule.onNodeWithTag("incall_rotate_yes").performScrollTo().assertIsDisplayed()
        for (tag in listOf("incall_mute", "incall_audio_route", "incall_video", "incall_video_more")) {
            assertTrue(tag, rule.onNodeWithTag(tag).assertIsDisplayed().getBoundsInRoot().right <= end.left)
        }
        rule.runOnUiThread { offerState = buttonOffer() }
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("incall_rotate_popup").fetchSemanticsNodes().isEmpty() }
        val button = rule.onNodeWithTag("incall_rotate_button").assertIsDisplayed().getBoundsInRoot()
        assertTrue("button $button covers End call $end", button.bottom <= end.top)
        shot("v2-small-font200-button")
    }

    @Test
    fun narrowLandscapeWindowKeepsThePopupLeftOfTheBar() {
        show(aid = true, font = 2f, width = 360.dp, height = 300.dp, offer = popupOffer())
        val end = rule.onNodeWithTag("incall_hangup_button").assertIsDisplayed().getBoundsInRoot()
        val popup = rule.onNodeWithTag("incall_rotate_popup").assertIsDisplayed().getBoundsInRoot()
        // 2D non-overlap, as in shortWindowKeepsTheOfferUsableAndClearOfEndCall: in a
        // 360x300 box the popup may sit above End call (bottom-bar layout) or left of
        // the side bar (landscape layout); either way it must not cover End call.
        assertTrue("popup $popup covers End call $end", popup.bottom <= end.top || popup.right <= end.left)
    }

    @Test
    fun shortWindowKeepsTheOfferUsableAndClearOfEndCall() {
        show(aid = true, width = 320.dp, height = 240.dp, offer = popupOffer())
        val end = rule.onNodeWithTag("incall_hangup_button").assertIsDisplayed().getBoundsInRoot()
        val popup = rule.onNodeWithTag("incall_rotate_popup").assertIsDisplayed().getBoundsInRoot()
        assertTrue("popup $popup covers End call $end", popup.bottom <= end.top || popup.right <= end.left)
        rule.onNodeWithTag("incall_rotate_yes").performScrollTo().assertIsDisplayed()
    }

    private fun shell(command: String) =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).let {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { s -> s.readBytes().decodeToString().trim() }
        }

    /** The real orientation hold: on for the visible stage only, never against the user's rotation lock. */
    @Test
    fun orientationIsHeldOnlyWhileTheVideoIsVisibleAndRotationIsAllowed() {
        val before = shell("settings get system accelerometer_rotation")
        val scenario = rule.activityRule.scenario
        val active = call
        fun requested(): Int { var o = -99; scenario.onActivity { o = it.requestedOrientation }; return o }
        fun await(expected: Int) = rule.waitUntil(5_000) { requested() == expected }
        // ActivityScenario's own wait for the invoker activity to pause/stop can
        // time out on a loaded emulator ("Activity stop timeout ... RESUMED" in
        // logcat) even though the app activity is fine; retry the transition
        // itself a few times. The assertions after each move are unchanged.
        fun moveTo(state: androidx.lifecycle.Lifecycle.State) {
            repeat(12) {
                try {
                    scenario.moveToState(state)
                    return
                } catch (e: AssertionError) {
                    Thread.sleep(1_000)
                }
            }
            scenario.moveToState(state)
        }
        try {
            shell("settings put system accelerometer_rotation 1")
            show(aid = false)
            await(ActivityInfo.SCREEN_ORIENTATION_LOCKED)
            moveTo(androidx.lifecycle.Lifecycle.State.CREATED)
            assertEquals("stopped", ActivityInfo.SCREEN_ORIENTATION_FULL_USER, requested())
            moveTo(androidx.lifecycle.Lifecycle.State.RESUMED)
            await(ActivityInfo.SCREEN_ORIENTATION_LOCKED)
            rule.runOnUiThread { call = call.copy(phase = CallPhase.ON_HOLD, localHold = LocalHoldState.HELD) }
            await(ActivityInfo.SCREEN_ORIENTATION_FULL_USER)
            rule.runOnUiThread { call = active }
            await(ActivityInfo.SCREEN_ORIENTATION_LOCKED)
            shell("settings put system accelerometer_rotation 0")
            await(ActivityInfo.SCREEN_ORIENTATION_FULL_USER)
        } finally {
            shell("settings put system accelerometer_rotation $before")
        }
    }
}
