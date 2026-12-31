package org.evensteven.phone.ui.incall

import android.content.Context
import android.view.HapticFeedbackConstants
import android.view.TextureView
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallMerge
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.ClosedCaptionOff
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PictureInPicture
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.SwapCalls
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import android.graphics.SurfaceTexture
import kotlin.math.roundToInt
import org.evensteven.phone.R
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.LiveCaptions
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.audioRouteLabelRes
import org.evensteven.phone.model.callPhaseLabelRes
import org.evensteven.phone.model.labelKey
import org.evensteven.phone.ui.seam.EvenStevenEventSinkSeam


/**
 * #1582: a TextureView that keeps its SurfaceTexture across window detach/attach.
 *
 * The in-call screen can be detached without destroying the Activity when the
 * user leaves the app and opens another app in a NEW TASK (e.g. Settings started
 * with FLAG_ACTIVITY_NEW_TASK). A plain TextureView releases the SurfaceTexture
 * on detach, which unbinds Linphone's preview window and stops the local camera
 * encoder from producing frames; the remote side then sees frozen/no outbound
 * video until the call screen is shown again.
 *
 * Returning false from [onSurfaceTextureDestroyed] keeps the SurfaceTexture alive
 * and tells the view to release it only when the view itself is released. The
 * texture is reattached in [onSurfaceTextureAvailable] when the same view is
 * attached to a new window (same call / same composition). [onRelease] still
 * reports null to the coordinator so normal teardown is unchanged.
 */
internal class RetainedSurfaceTextureView(
    context: android.content.Context,
    private val onPreviewView: (TextureView?) -> Unit,
) : TextureView(context) {
    private var retained: SurfaceTexture? = null
    private var released = false

    init {
        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                if (released) return
                if (retained != null && retained !== this@RetainedSurfaceTextureView.surfaceTexture) {
                    val keep = retained!!
                    retained = this@RetainedSurfaceTextureView.surfaceTexture ?: surface
                    // Reattach the kept texture so the camera/preview producer keeps the same surface.
                    runCatching { setSurfaceTexture(keep) }
                        .onSuccess { retained = keep }
                        .onFailure {
                            // Fallback: keep the newly provided surface.
                            retained = this@RetainedSurfaceTextureView.surfaceTexture ?: surface
                        }
                } else {
                    retained = this@RetainedSurfaceTextureView.surfaceTexture ?: surface
                }
                onPreviewView(this@RetainedSurfaceTextureView)
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                retained = surface
                // Keep the texture for a same-view reattach (NEW_TASK switch).
                // releaseForTeardown() releases it for real teardown.
                return false
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }
        onPreviewView(this)
    }

    fun releaseForTeardown() {
        released = true
        onPreviewView(null)
        val surface = retained
        retained = null
        // Only release if we own a detached retained surface; if attached, framework/view handles it.
        if (!isAttachedToWindow) {
            runCatching { surface?.release() }
        }
    }
}

private fun makeRetainedSurfaceTextureView(
    context: android.content.Context,
    onPreviewView: (TextureView?) -> Unit,
): RetainedSurfaceTextureView = RetainedSurfaceTextureView(context, onPreviewView)
/** Corner the self preview rests in. Physical corners: they do not flip in right-to-left. */
enum class SelfViewCorner(val right: Boolean, val bottom: Boolean) {
    TOP_RIGHT(true, false),
    BOTTOM_RIGHT(true, true),
    BOTTOM_LEFT(false, true),
    TOP_LEFT(false, false);

    /** Next corner clockwise: the no-drag way to move the preview. */
    fun next(): SelfViewCorner = entries[(ordinal + 1) % entries.size]

    companion object {
        /** Corner whose quarter of a [width] x [height] area holds the dropped preview's centre. */
        fun nearest(centerX: Float, centerY: Float, width: Float, height: Float): SelfViewCorner =
            entries.first { it.right == centerX >= width / 2 && it.bottom == centerY >= height / 2 }
    }
}

/** Self preview size in dp for a window: small, and wide when the window is wide. */
fun selfViewSizeDp(windowWidth: Float, windowHeight: Float): Pair<Float, Float> {
    val short = (minOf(windowWidth, windowHeight) * 0.24f).coerceIn(64f, 112f)
    val long = short * 4f / 3f
    return if (windowWidth > windowHeight) long to short else short to long
}

private val BAR_BUTTON = 52.dp
private val BAR_CLEARANCE = 84.dp
private val OVERLAY = Color.Black.copy(alpha = VIDEO_HEADER_SCRIM_ALPHA)
private val END_RED = Color(0xFFD93025)

/** Live accessibility state; TalkBack turned on during a call must bring the controls back. */
@Composable
internal fun rememberAccessibilityAid(): Boolean {
    val context = LocalContext.current
    val manager = remember(context) {
        context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
    }
    fun read() = InCallLogic.accessibilityEnabledForAutoHide(
        touchExplorationEnabled = manager?.isTouchExplorationEnabled == true,
        accessibilityServiceEnabled = manager?.isEnabled == true
    )
    var enabled by remember(manager) { mutableStateOf(read()) }
    DisposableEffect(manager) {
        val state = AccessibilityManager.AccessibilityStateChangeListener { enabled = read() }
        val touch = AccessibilityManager.TouchExplorationStateChangeListener { enabled = read() }
        manager?.addAccessibilityStateChangeListener(state)
        manager?.addTouchExplorationStateChangeListener(touch)
        onDispose {
            manager?.removeAccessibilityStateChangeListener(state)
            manager?.removeTouchExplorationStateChangeListener(touch)
        }
    }
    return enabled
}

/**
 * Everything drawn over the picture of a video call. The picture owns the
 * screen: End call is the only control that never fades, one compact bar comes
 * back on tap, and rare actions sit behind More. In landscape the bar stands at
 * the right edge, so it covers no face and leaves the bottom to the captions.
 */
@Composable
internal fun VideoCallOverlay(
    call: UnifiedCallInfo,
    controlsShown: Boolean,
    remoteVideoLive: Boolean,
    routeDisplay: ReportedRouteDisplay,
    captions: LiveCaptions?,
    keypadVisible: Boolean,
    moreOpen: Boolean,
    selfViewCorner: SelfViewCorner,
    recordingEnabled: Boolean,
    recordingActive: Boolean,
    canSwap: Boolean,
    onMoreOpen: (Boolean) -> Unit,
    onSelfViewCorner: (SelfViewCorner) -> Unit,
    onPreviewView: (TextureView?) -> Unit,
    onInteraction: () -> Unit,
    onToggleMute: () -> Unit,
    onAudioRoute: () -> Unit,
    onToggleVideo: () -> Unit,
    onSwitchCamera: () -> Unit,
    onToggleHold: () -> Unit,
    onToggleKeypad: () -> Unit,
    onMerge: () -> Unit,
    onSwap: () -> Unit,
    onToggleRecording: () -> Unit,
    onVerifyEncryption: () -> Unit,
    onStats: () -> Unit,
    onHangup: () -> Unit,
    eventsSink: EvenStevenEventSinkSeam,
    /**
     * Controls whether the own picture (PIP) is visible in the UI.
     * Hiding it only removes the preview UI; video continues to be sent.
     * Toggling is done from the More menu.
     */
    onToggleSelfView: () -> Unit = {},
    /**
     * Whether captions are currently enabled.
     * Default true: captions show when available.
     * Toggling is done from the More menu.
     */
    captionsEnabled: Boolean = true,
    /**
     * Callback when the user toggles captions on/off from the More menu.
     */
    onCaptionsToggle: (Boolean) -> Unit = {},
    /**
     * Current state of the own picture visibility.
     * true = visible, false = hidden (only UI removed, video still sent).
     */
    selfViewVisible: Boolean = true,
    /**
     * Rotation offer state (the machine in VideoRotateLogic), independent of
     * [controlsShown]: drawn while its phase is BUTTON or POPUP. Callers that
     * do not run the offer (previews) get the default NONE state.
     */
    rotateOffer: RotateOfferState = RotateOfferState(shown = VideoShownOrientation.PORTRAIT),
    onRotateButtonTap: () -> Unit = {},
    onRotateYes: () -> Unit = {},
    onRotateNo: () -> Unit = {},
    /** #833: height in pixels a failure banner above this screen may take; 0 for none. */
    onSpareHeight: (Int) -> Unit,
    status: @Composable () -> Unit,
    /** The ZRTP code to compare; comes and goes with the bar, the lock in the status says the rest. */
    securityNotice: @Composable () -> Unit,
    /** Things the user must see at once: a video request, a failure, a second call. */
    notices: @Composable () -> Unit,
    participants: @Composable () -> Unit,
    keypad: @Composable () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
        val areaWidth = maxWidth
        val areaHeight = maxHeight
        val sideBar = areaWidth > areaHeight && areaHeight >= 244.dp
        // The upright picture can give up height; the rest is for the bar, the
        // subtitles and the self preview. In landscape there is none to give.
        val sparePx = with(LocalDensity.current) {
            if (sideBar) 0 else (areaHeight - 400.dp).coerceAtLeast(0.dp).roundToPx()
        }
        val reportSpare by rememberUpdatedState(onSpareHeight)
        LaunchedEffect(sparePx) { reportSpare(sparePx) }
        DisposableEffect(Unit) { onDispose { reportSpare(0) } }
        val density = LocalDensity.current
        var noticesHeight by remember { mutableIntStateOf(0) }
        var captionsHeight by remember { mutableIntStateOf(0) }
        // A floor, so the preview does not jump with every short caption line.
        val captionRoom = if (captionsHeight == 0) 0.dp else {
            with(density) { captionsHeight.toDp() + 8.dp }.coerceAtLeast(if (sideBar) 60.dp else 88.dp)
        }
        // End call keeps its full size in a narrow split window; the bar gives way.
        val barButton = ((areaWidth - 92.dp) / 4).coerceIn(24.dp, BAR_BUTTON)
        // The upright bar gives way in the same manner on a short landscape screen.
        val sideButton = ((areaHeight - 84.dp) / 4).coerceIn(40.dp, BAR_BUTTON)

        if (!remoteVideoLive) {
            RemoteVideoOff(call, onToggleHold, Modifier.align(Alignment.Center), eventsSink = eventsSink)
        }

        if (call.localVideoEnabled) {
            val (w, h) = selfViewSizeDp(areaWidth.value, areaHeight.value)
            SelfView(
                call = call,
                corner = selfViewCorner,
                areaWidth = areaWidth.value,
                areaHeight = areaHeight.value,
                width = w,
                height = h,
                insetRight = if (sideBar) BAR_CLEARANCE.value else 12f,
                insetTop = 28f + 24f * density.fontScale + with(density) { noticesHeight.toDp() }.value,
                insetBottom = ((if (sideBar) 12.dp else BAR_CLEARANCE) + captionRoom).value,
                onCorner = onSelfViewCorner,
                onPreviewView = onPreviewView,
                onSwitchCamera = onSwitchCamera,
                visible = selfViewVisible,
                modifier = Modifier.align(AbsoluteAlignment.TopLeft),
                eventsSink = eventsSink,
            )
        }

        VideoSubtitles(
            captions = captions,
            showCaptions = captionsEnabled,
            maxHeight = areaHeight * 0.3f,
            onHeight = { captionsHeight = it },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .absolutePadding(
                    left = if (sideBar) BAR_CLEARANCE else 12.dp,
                    right = if (sideBar) BAR_CLEARANCE else 12.dp,
                    bottom = if (sideBar) 12.dp else BAR_CLEARANCE
                )
        )

        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                // Beside the bar, never under it: a notice has buttons at its right end.
                .absolutePadding(left = 12.dp, right = if (sideBar) BAR_CLEARANCE else 12.dp, top = 8.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                AnimatedVisibility(controlsShown, Modifier.weight(1f, fill = false), fadeIn(tween(CONTROLS_FADE_IN_MS)), fadeOut(tween(CONTROLS_FADE_OUT_MS))) {
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(OVERLAY)
                            .padding(horizontal = 12.dp, vertical = 4.dp)
                            .testTag("incall_video_status"),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val peer = rememberPeer(call)
                        Column(Modifier.weight(1f, fill = false)) {
                            Text(
                                text = peer.titleOrUnknown(),
                                style = MaterialTheme.typography.labelLarge,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            SentNameLine(peer, Color.White)
                            PersonalLabelLine(peer, Color.White)
                        }
                        status()
                        if (call.transportType == CallTransportType.SIP && call.mediaEncryption != SipMediaEncryption.NONE) {
                            Icon(
                                if (call.encryptionVerified) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                                contentDescription = call.mediaEncryption.shortLabel,
                                tint = if (call.encryptionVerified) Color(0xFF81C995) else Color(0xFFFDBA5C),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
                // These two stay when the bar fades: the user must never wonder.
                if (call.isMuted && !controlsShown) {
                    Icon(
                        Icons.Rounded.MicOff,
                        contentDescription = stringResource(R.string.mute),
                        tint = Color.White,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(OVERLAY)
                            .padding(6.dp)
                            .size(18.dp)
                    )
                }
                if (recordingActive) {
                    Text(
                        text = stringResource(R.string.recording_active),
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White,
                        maxLines = 1,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(END_RED)
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
            Column(Modifier.onSizeChanged { noticesHeight = it.height }) {
                AnimatedVisibility(controlsShown, enter = fadeIn(tween(CONTROLS_FADE_IN_MS)), exit = fadeOut(tween(CONTROLS_FADE_OUT_MS))) { Column { securityNotice() } }
                notices()
            }
        }

        val panelOpen = keypadVisible || moreOpen
        BackHandler(enabled = panelOpen) {
            if (keypadVisible) onToggleKeypad() else onMoreOpen(false)
        }
        if (panelOpen) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                contentColor = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .align(if (sideBar) AbsoluteAlignment.BottomRight else Alignment.BottomCenter)
                    .absolutePadding(
                        left = 12.dp,
                        right = if (sideBar) BAR_CLEARANCE else 12.dp,
                        top = 8.dp,
                        bottom = if (sideBar) 8.dp else BAR_CLEARANCE
                    )
                    .widthIn(max = 360.dp)
                    .testTag("incall_video_panel")
            ) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp)) {
                    if (keypadVisible) {
                        keypad()
                        MoreRow(Icons.Rounded.Dialpad, stringResource(R.string.close), InCallTags.KEYPAD, eventsSink = eventsSink) {
                            onToggleKeypad()
                        }
                    } else {
                        Text(
                            text = listOf(call.lineLabel, call.remoteNumber, call.detailBadge)
                                .filter { it.isNotBlank() }.joinToString(" \u00b7 "),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp).testTag("incall_video_line")
                        )
                        val run = { action: () -> Unit -> onMoreOpen(false); action() }
                        if (InCallLogic.shouldShowSwitchCameraTile(call.localVideoEnabled, call.canSwitchCamera)) {
                            MoreRow(Icons.Rounded.Cameraswitch, stringResource(R.string.switch_camera), "incall_video_flip", eventsSink = eventsSink) {
                                run(onSwitchCamera)
                            }
                        }
                        if (call.localVideoEnabled) {
                            // Stays open: the user may tap on to the corner they want.
                            MoreRow(Icons.Rounded.PictureInPicture, stringResource(R.string.video_move_self_view), "incall_video_move_self", eventsSink = eventsSink) {
                                onSelfViewCorner(selfViewCorner.next())
                            }
                        }
                        if (call.localVideoEnabled) {
                            MoreRow(
                                if (!selfViewVisible) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff,
                                stringResource(if (selfViewVisible) R.string.hide_self_view else R.string.show_self_view),
                                "incall_video_hide_self",
                                eventsSink = eventsSink
                            ) { run(onToggleSelfView) }
                        }
                        if (!call.isOnHold && call.canToggleHold) {
                            MoreRow(Icons.Rounded.Pause, stringResource(R.string.hold), InCallTags.HOLD, eventsSink = eventsSink) { run(onToggleHold) }
                        }
                        if (call.canSendDtmf) {
                            MoreRow(Icons.Rounded.Dialpad, stringResource(R.string.keypad), InCallTags.KEYPAD, eventsSink = eventsSink) { run(onToggleKeypad) }
                        }
                        if (canSwap) {
                            MoreRow(Icons.Rounded.SwapCalls, stringResource(R.string.swap), InCallTags.SECONDARY_SWAP, eventsSink = eventsSink) { run(onSwap) }
                        }
                        if (call.canMerge) {
                            MoreRow(Icons.AutoMirrored.Rounded.CallMerge, stringResource(R.string.merge), InCallTags.MERGE, eventsSink = eventsSink) { run(onMerge) }
                        }
                        if (recordingActive || recordingEnabled) {
                            MoreRow(
                                Icons.Rounded.Mic,
                                stringResource(if (recordingActive) R.string.recording_stop else R.string.recording_start),
                                InCallTags.RECORDING,
                                eventsSink = eventsSink
                            ) { run(onToggleRecording) }
                        }
                        if (call.zrtpSasToken.isNotBlank()) {
                            MoreRow(
                                if (call.encryptionVerified) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                                stringResource(R.string.zrtp_dialog_title),
                                InCallTags.ENCRYPTION_CHIP,
                                state = onOff(call.encryptionVerified),
                                eventsSink = eventsSink
                            ) { run(onVerifyEncryption) }
                        }
                        MoreRow(
                            if (captionsEnabled) Icons.Rounded.ClosedCaption else Icons.Rounded.ClosedCaptionOff,
                            stringResource(if (captionsEnabled) R.string.captions_on else R.string.captions_off),
                            InCallTags.CAPTIONS,
                            state = onOff(captionsEnabled),
                            eventsSink = eventsSink
                        ) { onCaptionsToggle(!captionsEnabled) }
                        MoreRow(Icons.Rounded.Info, stringResource(R.string.call_stats_title), InCallTags.STATS, eventsSink = eventsSink) { run(onStats) }
                        participants()
                    }
                }
            }
        }

        val buttons: @Composable () -> Unit = {
            BarButton(
                icon = if (call.isMuted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                label = stringResource(R.string.mute),
                active = call.isMuted,
                state = onOff(call.isMuted),
                // Fading controls take no clicks: disabled (but still drawn)
                // for the whole fade-out until AnimatedVisibility removes them.
                enabled = controlsShown,
                tag = InCallTags.MUTE,
                width = if (sideBar) BAR_BUTTON else barButton,
                height = if (sideBar) sideButton else BAR_BUTTON,
                eventsSink = eventsSink
            ) { onInteraction(); onToggleMute() }
            BarButton(
                icon = audioRouteIcon(routeDisplay.primary),
                label = stringResource(audioRouteLabelRes(routeDisplay.primary.labelKey)),
                active = routeDisplay.primary != AudioRoute.EARPIECE,
                state = if (routeDisplay.pending) stringResource(R.string.audio_route_pending) else null,
                enabled = controlsShown,
                tag = InCallTags.AUDIO_ROUTE,
                width = if (sideBar) BAR_BUTTON else barButton,
                height = if (sideBar) sideButton else BAR_BUTTON,
                eventsSink = eventsSink
            ) { onInteraction(); onAudioRoute() }
            BarButton(
                icon = if (call.localVideoEnabled) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff,
                label = stringResource(R.string.video),
                active = !call.localVideoEnabled,
                enabled = controlsShown &&
                    (call.phase == CallPhase.ACTIVE || call.phase == CallPhase.CONNECTING),
                state = onOff(call.localVideoEnabled),
                tag = InCallTags.VIDEO,
                width = if (sideBar) BAR_BUTTON else barButton,
                height = if (sideBar) sideButton else BAR_BUTTON,
                eventsSink = eventsSink
            ) { onInteraction(); onToggleVideo() }
            BarButton(
                icon = Icons.Rounded.MoreVert,
                label = stringResource(R.string.in_call_more),
                active = moreOpen,
                state = onOff(moreOpen),
                enabled = controlsShown,
                tag = "incall_video_more",
                width = if (sideBar) BAR_BUTTON else barButton,
                height = if (sideBar) sideButton else BAR_BUTTON,
                eventsSink = eventsSink
            ) {
                onInteraction()
                if (keypadVisible) onToggleKeypad()
                onMoreOpen(!moreOpen)
            }
        }
        if (sideBar) {
            Column(
                modifier = Modifier.align(AbsoluteAlignment.BottomRight).padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                AnimatedVisibility(controlsShown, enter = fadeIn(tween(CONTROLS_FADE_IN_MS)), exit = fadeOut(tween(CONTROLS_FADE_OUT_MS))) {
                    Column(Modifier.clip(CircleShape).background(OVERLAY)) { buttons() }
                }
                EndCallButton(call, onInteraction, onHangup, eventsSink = eventsSink)
            }
        } else {
            Row(
                modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // The space stays when the bar fades, so End call never moves under a finger.
                Box(Modifier.size(width = barButton * 4, height = BAR_BUTTON)) {
                    androidx.compose.animation.AnimatedVisibility(controlsShown, enter = fadeIn(tween(CONTROLS_FADE_IN_MS)), exit = fadeOut(tween(CONTROLS_FADE_OUT_MS))) {
                        Row(Modifier.clip(CircleShape).background(OVERLAY)) { buttons() }
                    }
                }
                EndCallButton(call, onInteraction, onHangup, eventsSink = eventsSink)
            }
        }

        // Rotation offer, independent of the fading bar. The button floats at
        // the vertical centre of the edge opposite the self preview (the
        // left edge in side-bar landscape, where the bar owns the right), so
        // it covers neither End call nor the bar at any window or font size;
        // the popup sits centre-screen in portrait (well above the bottom
        // bar) and at the left edge in landscape (well left of the side bar).
        // A very short window has no room above the bar: stay away from End call's side.
        val offerOnLeft = sideBar || selfViewCorner.right || areaHeight < 200.dp
        AnimatedVisibility(
            visible = rotateOffer.buttonVisible,
            enter = fadeIn(tween(CONTROLS_FADE_IN_MS)),
            exit = fadeOut(tween(CONTROLS_FADE_OUT_MS)),
            modifier = Modifier
                .align(if (offerOnLeft) AbsoluteAlignment.CenterLeft else AbsoluteAlignment.CenterRight)
                .absolutePadding(
                    left = if (offerOnLeft) 12.dp else 0.dp,
                    right = if (offerOnLeft) 0.dp else 12.dp,
                )
        ) {
            RotateOfferButton(onTap = onRotateButtonTap, enabled = rotateOffer.buttonVisible, eventsSink = eventsSink)
        }
        AnimatedVisibility(
            visible = rotateOffer.popupVisible,
            enter = fadeIn(tween(CONTROLS_FADE_IN_MS)),
            exit = fadeOut(tween(CONTROLS_FADE_OUT_MS)),
            modifier = Modifier
                .align(if (sideBar) AbsoluteAlignment.CenterLeft else Alignment.Center)
                .absolutePadding(
                    left = if (sideBar) 12.dp else 16.dp,
                    right = if (sideBar) BAR_CLEARANCE else 16.dp,
                    // Equal, so it stays centred, unless the window is short; a tall popup
                    // scrolls instead of covering End call.
                    top = if (sideBar || areaHeight < 400.dp) 8.dp else BAR_CLEARANCE,
                    bottom = if (sideBar) 8.dp else BAR_CLEARANCE,
                )
        ) {
            RotateOfferPopup(onYes = onRotateYes, onNo = onRotateNo, enabled = rotateOffer.popupVisible, eventsSink = eventsSink)
        }
    }
}

/** The floating rotate button: one clear icon, a full-size touch target. */
@Composable
private fun RotateOfferButton(onTap: () -> Unit, enabled: Boolean, eventsSink: EvenStevenEventSinkSeam) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(56.dp)
            .clip(CircleShape)
            .background(OVERLAY)
            .clickable(enabled = enabled) {
                eventsSink.press(InCallTags.ROTATE_BUTTON)
                onTap()
            }
            .testTag(InCallTags.ROTATE_BUTTON)
    ) {
        Icon(
            Icons.Rounded.ScreenRotation,
            contentDescription = stringResource(R.string.incall_rotate),
            tint = Color.White,
            modifier = Modifier.size(28.dp)
        )
    }
}

/** The brief "Would you like to rotate?" popup, with Yes and No. */
@Composable
private fun RotateOfferPopup(onYes: () -> Unit, onNo: () -> Unit, enabled: Boolean, eventsSink: EvenStevenEventSinkSeam) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.widthIn(max = 320.dp).testTag(InCallTags.ROTATE_POPUP)
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(
                text = stringResource(R.string.incall_rotate_question),
                style = MaterialTheme.typography.titleMedium,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = {
                        eventsSink.press(InCallTags.ROTATE_NO)
                        onNo()
                    },
                    enabled = enabled,
                    modifier = Modifier.testTag(InCallTags.ROTATE_NO)
                ) {
                    Text(stringResource(R.string.incall_rotate_no))
                }
                TextButton(
                    onClick = {
                        eventsSink.press(InCallTags.ROTATE_YES)
                        onYes()
                    },
                    enabled = enabled,
                    modifier = Modifier.testTag(InCallTags.ROTATE_YES)
                ) {
                    Text(stringResource(R.string.incall_rotate_yes))
                }
            }
        }
    }
}

@Composable
private fun onOff(on: Boolean): String =
    stringResource(if (on) R.string.access_state_on else R.string.access_state_off)

/** Icon-only so a large font cannot break the bar; the label is spoken. */
@Composable
private fun BarButton(
    icon: ImageVector,
    label: String,
    active: Boolean,
    state: String?,
    tag: String,
    width: Dp,
    height: Dp,
    enabled: Boolean = true,
    eventsSink: EvenStevenEventSinkSeam,
    onClick: () -> Unit,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(width, height)
            .padding(2.dp)
            .clip(CircleShape)
            .background(if (active) Color.White else Color.Transparent)
            .clickable(enabled = enabled) {
                InCallEventSites.pressTile(eventsSink.dispatcher, tag, active, enabled, state)
                onClick()
            }
            .testTag(tag)
            .semantics(mergeDescendants = true) { state?.let { stateDescription = it } }
    ) {
        Icon(
            icon,
            contentDescription = label,
            tint = (if (active) Color.Black else Color.White).copy(alpha = if (enabled) 1f else 0.4f),
            modifier = Modifier.size(26.dp)
        )
    }
}

@Composable
private fun EndCallButton(
    call: UnifiedCallInfo,
    onInteraction: () -> Unit,
    onHangup: () -> Unit,
    eventsSink: EvenStevenEventSinkSeam,
) {
    val view = LocalView.current
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(60.dp)
            .clip(CircleShape)
            .background(END_RED)
            .clickable {
                onInteraction()
                eventsSink.press(
                    InCallTags.HANGUP,
                    before = "phase=${call.phase.name};conference=${call.isConference}"
                )
                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onHangup()
            }
            .testTag(InCallTags.HANGUP)
    ) {
        Icon(
            Icons.Rounded.CallEnd,
            contentDescription = stringResource(R.string.hangup),
            tint = Color.White,
            modifier = Modifier.size(30.dp)
        )
    }
}

@Composable
private fun MoreRow(
    icon: ImageVector,
    label: String,
    tag: String,
    enabled: Boolean = true,
    state: String? = null,
    eventsSink: EvenStevenEventSinkSeam,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(12.dp))
            .alpha(if (enabled) 1f else 0.4f)
            .clickable(enabled = enabled) {
                InCallEventSites.pressButton(eventsSink.dispatcher, tag)
                onClick()
            }
            .testTag(tag)
            .semantics { state?.let { stateDescription = it } }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(16.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

/** Remote picture off or call held (#631): says so, and offers Resume right there. */
@Composable
private fun RemoteVideoOff(
    call: UnifiedCallInfo,
    onToggleHold: () -> Unit,
    modifier: Modifier,
    eventsSink: EvenStevenEventSinkSeam,
) {
    Column(
        modifier = modifier.padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        val peer = rememberPeer(call)
        Text(
            text = peer.titleOrUnknown(),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        SentNameLine(peer, MaterialTheme.colorScheme.onSurfaceVariant)
        PersonalLabelLine(peer, MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            text = stringResource(
                when {
                    call.isOnHold -> R.string.phase_on_hold
                    // Not connected yet: say how far the call is, not that a picture is missing.
                    call.phase != CallPhase.ACTIVE -> callPhaseLabelRes(call.phase.labelKey)
                    else -> R.string.in_call_remote_video_off
                }
            ),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("incall_video_remote_off")
        )
        // Stays, greyed out, until the other side confirms the resume.
        if (call.isOnHold && (call.canToggleHold || call.holdPending)) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.widthIn(max = 240.dp)
            ) {
                MoreRow(
                    Icons.Rounded.PlayArrow, stringResource(R.string.resume), InCallTags.HOLD,
                    enabled = call.canToggleHold,
                    eventsSink = eventsSink
                ) { onToggleHold() }
            }
        }
    }
}

/**
 * Own camera: small, draggable, snaps to a corner. All sizes in dp.
 *
 * #1616: the preview view stays mounted while [visible] is false, so the
 * engine keeps its preview window and the camera keeps sending video; only
 * the small picture is hidden.
 */
@Composable
private fun SelfView(
    call: UnifiedCallInfo,
    corner: SelfViewCorner,
    areaWidth: Float,
    areaHeight: Float,
    width: Float,
    height: Float,
    insetRight: Float,
    insetTop: Float,
    insetBottom: Float,
    onCorner: (SelfViewCorner) -> Unit,
    onPreviewView: (TextureView?) -> Unit,
    onSwitchCamera: () -> Unit,
    visible: Boolean = true,
    modifier: Modifier,
    eventsSink: EvenStevenEventSinkSeam,
) {
    var dragX by remember { mutableFloatStateOf(0f) }
    var dragY by remember { mutableFloatStateOf(0f) }
    val restX = if (corner.right) areaWidth - width - insetRight else 12f
    val restY = if (corner.bottom) areaHeight - height - insetBottom else insetTop
    val drop by rememberUpdatedState {
        val target = SelfViewCorner.nearest(
            restX + dragX + width / 2, restY + dragY + height / 2, areaWidth, areaHeight
        )
        dragX = 0f
        dragY = 0f
        onCorner(target)
    }
    val label = stringResource(R.string.video_self_view)
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color.Black,
        shadowElevation = 6.dp,
        modifier = modifier
            .absoluteOffset {
                IntOffset(
                    ((restX + dragX) * density).roundToInt(),
                    ((restY + dragY) * density).roundToInt()
                )
            }
            .size(width.dp, height.dp)
            .clip(RoundedCornerShape(14.dp))
            // #1616: hidden keeps the view mounted (the engine keeps its
            // preview window and the camera keeps sending), so only the
            // picture disappears - and with it every interaction.
            .alpha(if (visible) 1f else 0f)
            .clickable(
                enabled = visible && InCallLogic.shouldShowSwitchCameraTile(call),
                onClickLabel = stringResource(R.string.switch_camera)
            ) {
                eventsSink.press(InCallTags.CAMERA_PIP, before = "canSwitch=${call.canSwitchCamera}")
                onSwitchCamera()
            }
            // #1616: the key follows visibility, so hiding cancels the drag
            // and showing re-arms it on the same mounted preview view.
            .pointerInput(visible) {
                if (!visible) return@pointerInput
                detectDragGestures(onDragEnd = { drop() }, onDragCancel = { drop() }) { change, amount ->
                    change.consume()
                    dragX += amount.x / density
                    dragY += amount.y / density
                }
            }
            .testTag("incall_local_video_pip")
            .semantics { if (visible) { contentDescription = label } }
    ) {
        AndroidView(
            factory = { ctx -> makeRetainedSurfaceTextureView(ctx, onPreviewView) },
            onRelease = { view -> (view as? RetainedSurfaceTextureView)?.releaseForTeardown() ?: onPreviewView(null) },
            modifier = Modifier.fillMaxSize()
        )
    }
}

/**
 * Captions as film subtitles: the newest two lines over the lower picture. A
 * long line keeps its END in view, because that is what was just said. Same
 * privacy rule as [InCallCaptions]: nothing said is composed while locked.
 */
@Composable
private fun VideoSubtitles(captions: LiveCaptions?, showCaptions: Boolean, maxHeight: Dp, onHeight: (Int) -> Unit, modifier: Modifier) {
    if (captions == null) return
    val ui = InCallCaptionsLogic.reduce(captions, rememberKeyguardLocked())
    if (!shouldShowVideoCaptions(showCaptions, ui.visible)) return
    val near = stringResource(R.string.captions_speaker_near)
    val far = stringResource(R.string.captions_speaker_far)
    val paused = stringResource(R.string.captions_paused_cant_keep_up)
    val gapText = stringResource(R.string.captions_gap)
    val gapSpoken = stringResource(R.string.captions_gap_description)
    val states = if (ui.locked) listOf(stringResource(R.string.captions_locked_placeholder)) else listOfNotNull(
        paused.takeIf { ui.paused },
        ui.pausedSide?.let {
            stringResource(R.string.captions_speaker_line, if (it == CaptionDirection.NEAR) near else far, paused)
        },
        stringResource(R.string.captions_no_engine).takeIf { ui.unavailable },
    )
    val lines = if (ui.locked) emptyList() else ui.lines.takeLast(2)
    if (states.isEmpty() && lines.isEmpty()) return
    val height by rememberUpdatedState(onHeight)
    DisposableEffect(Unit) { onDispose { height(0) } }
    Column(
        modifier = modifier
            .widthIn(max = 560.dp)
            .heightIn(max = maxHeight)
            .onSizeChanged { height(it.height) }
            .clip(RoundedCornerShape(10.dp))
            .background(OVERLAY)
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .testTag("incall_video_subtitles")
            .semantics { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        states.forEach { SubtitleText(it) }
        // Only what was said is cut when it is too long, and only at its start.
        Box(Modifier.clipToBounds(), contentAlignment = Alignment.BottomCenter) {
            Column(
                modifier = Modifier.wrapContentHeight(Alignment.Bottom, unbounded = true),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                lines.forEach { line ->
                    if (line.isGap) SubtitleText(gapText, Modifier.semantics { contentDescription = gapSpoken })
                    else SubtitleText(
                        stringResource(
                            R.string.captions_speaker_line,
                            if (line.direction == CaptionDirection.NEAR) near else far,
                            line.text
                        )
                    )
                }
            }
        }
    }
}

@Composable
private fun SubtitleText(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = MaterialTheme.typography.bodyLarge, color = Color.White, textAlign = TextAlign.Center)
}
