package org.evensteven.phone.ui.incall

import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.Density
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionSegment
import org.evensteven.phone.model.CaptionsState
import org.evensteven.phone.model.LiveCaptions
import org.evensteven.phone.model.LocalHoldState
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertEquals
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

    private val captions = LiveCaptions(
        callKey = "call-1",
        state = CaptionsState.LIVE,
        segments = listOf(
            CaptionSegment(1, CaptionDirection.NEAR, CaptionKind.FINAL, "Can you see me now?", 1),
            CaptionSegment(2, CaptionDirection.FAR, CaptionKind.FINAL, "Yes, the picture is very clear, and I can see the garden behind you.", 2)
        ),
        partials = emptyMap()
    )

    private fun show(aid: Boolean, landscape: Boolean = false, font: Float = 1f, captions: LiveCaptions? = null) {
        if (landscape) {
            rule.runOnUiThread { rule.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            rule.waitUntil(10_000) { rule.activity.resources.configuration.run { screenWidthDp > screenHeightDp } }
        }
        rule.runOnUiThread { rule.activity.enableEdgeToEdge() }
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, font)) {
                MaterialTheme(darkColorScheme()) {
                    PixelInCallScreen(
                        call = call, secondary = null, isOled = false, showKeypad = keypad,
                        onToggleKeypad = { keypad = !keypad }, onAnswer = {}, onAnswerVideo = {}, onDecline = {},
                        onHangup = { hangups++ }, onToggleMute = { call = call.copy(isMuted = !call.isMuted) },
                        onToggleHold = {}, onToggleVideo = {}, onRespondVideoUpgrade = {}, onSwitchCamera = {},
                        onBindVideoWindows = { r, p -> views[0] = r as? TextureView; views[1] = p as? TextureView },
                        onVerifyZrtp = {}, onLoadSipCallStats = { null }, onSwap = {}, onMerge = {},
                        onSelectAudioRoute = {}, dtmfTyped = "", onDtmfDigit = {}, presentationAllowsName = true,
                        captions = captions,
                        accessibilityAidOverride = aid,
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    private fun shot(name: String) {
        if (InstrumentationRegistry.getArguments().getString("shots") == null) return
        rule.waitUntil(5_000) { views.filterNotNull().all { it.isAvailable } }
        rule.runOnUiThread { views.forEachIndexed { i, v -> v?.let { paint(it, far = i == 0) } } }
        Thread.sleep(600)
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
    private fun waitGone(tag: String) =
        rule.waitUntil(8_000) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() }

    @Test
    fun controlsFadeAndComeBackOnTapWhileEndCallStays() {
        show(aid = false)
        shot("portrait-controls")
        val end = rule.onNodeWithTag("incall_hangup_button").assertIsDisplayed().getBoundsInRoot()
        waitGone("incall_mute")
        gone("incall_video_status")
        gone("incall_audio_route")
        assertEquals(end, rule.onNodeWithTag("incall_hangup_button").assertIsDisplayed().getBoundsInRoot())
        shot("portrait-faded")
        rule.onNodeWithContentDescription("Video").performClick()
        rule.onNodeWithTag("incall_mute").assertIsDisplayed()
        rule.onNodeWithTag("incall_audio_route").assertIsDisplayed()
        rule.onNodeWithTag("incall_hangup_button").performClick()
        assertEquals(1, hangups)
    }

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
        rule.onNodeWithTag("incall_camera_pip").performTouchInput {
            swipe(center, center.copy(x = center.x - 3 * width, y = center.y + 4 * height), 400)
        }
        rule.waitForIdle()
        val pip = rule.onNodeWithTag("incall_camera_pip").getBoundsInRoot()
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
        val end = rule.onNodeWithTag("incall_hangup_button").assertIsDisplayed().getBoundsInRoot()
        assertTrue(end.left > rule.onRoot().getBoundsInRoot().right * 0.8f)
        assertTrue(rule.onNodeWithTag("incall_video_subtitles").getBoundsInRoot().right <= end.left)
        waitGone("incall_mute")
        rule.onNodeWithTag("incall_hangup_button").assertIsDisplayed()
        shot("landscape-faded")
    }

    @Test
    fun heldCallShowsNoPictureAndOffersResume() {
        call = call.copy(phase = CallPhase.ON_HOLD, localHold = LocalHoldState.HELD)
        show(aid = false)
        rule.onNodeWithTag("incall_remote_video_off").assertIsDisplayed()
        rule.onNodeWithTag("incall_hold").assertIsDisplayed()
        assertEquals(null, views[0])
        shot("portrait-held")
    }
}
