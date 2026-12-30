package org.evensteven.phone.ui.incall

import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.TextureView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallMerge
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.HeadsetMic
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PhoneInTalk
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SimCard
import androidx.compose.material.icons.rounded.SwapCalls
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.zIndex
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import org.evensteven.phone.R
import org.evensteven.phone.BuildConfig
import org.evensteven.phone.ui.seam.EvenStevenEventSinkSeam
import org.evensteven.phone.lab.LabAudioRegistry
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CaptionPlan
import org.evensteven.phone.model.LiveCaptions
import org.evensteven.phone.model.NearCaptions
import org.evensteven.phone.model.NoCaptionsReason
import org.evensteven.phone.model.SlowPhoneCaptions
import org.evensteven.phone.model.SecondaryCallInfo
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.sip.CallProblem
import org.evensteven.phone.sip.CallQualitySummary
import org.evensteven.phone.sip.BluetoothHeadsetNoticePolicy
import org.evensteven.phone.ui.CallProblemLine
import org.evensteven.phone.ui.CallQualityReportDialog
import org.evensteven.phone.ui.CallQualityScore
import org.evensteven.phone.ui.CallQualityVerdict
import org.evensteven.phone.model.SipFailureText
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.protection
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.VideoFailure
import org.evensteven.phone.model.audioRouteLabelRes
import org.evensteven.phone.model.callPhaseLabelRes
import org.evensteven.phone.ui.CappedFontScale
import org.evensteven.phone.model.labelKey
import org.evensteven.phone.model.screeningNotice
import org.evensteven.phone.labcontrol.RegisterLabHost
import org.evensteven.events.EvenStevenTextDeduper

@Composable
internal fun PixelInCallScreen(
    call: UnifiedCallInfo,
    secondary: SecondaryCallInfo?,
    isOled: Boolean,
    showKeypad: Boolean,
    onToggleKeypad: () -> Unit,
    onAnswer: () -> Unit,
    onAnswerVideo: () -> Unit,
    onDecline: () -> Unit,
    onHangup: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleHold: () -> Unit,
    onToggleVideo: () -> Unit,
    onToggleSelfView: () -> Unit = {},
    onRespondVideoUpgrade: (Boolean) -> Unit,
    onSwitchCamera: () -> Unit,
    onBindVideoWindows: (remote: Any?, preview: Any?) -> Unit,
    onVerifyZrtp: (Boolean) -> Unit,
    onLoadSipCallStats: (String) -> SipCallStatsSnapshot?,
    /** What is wrong right now, worst first (SIP calls only). */
    callProblems: List<CallProblem> = emptyList(),
    onLoadCallQuality: (String) -> CallQualitySummary? = { null },
    onSwap: () -> Unit,
    onMerge: () -> Unit,
    onEndParticipant: (String) -> Unit = {},
    recordingEnabled: Boolean = false,
    recordingActive: Boolean = false,
    onToggleRecording: () -> Unit = {},
    onSelectAudioRoute: (AudioRoute) -> Unit,
    /** #833: the height in pixels no control uses now; 0 when there is none or it is not known. */
    onSpareHeight: (Int) -> Unit = {},
    /**
     * Actual Android playback route while the device sampler has data
     * (#56), else null: the engine-confirmed route stays in charge.
     */
    actualPlayback: AudioRoute? = null,
    /** Actual Android capture route while sampled, else null. */
    actualCapture: AudioRoute? = null,
    /**
     * Monotonic stamp (SystemClock.elapsedRealtime) of the newest actual-routes
     * emission that reached the coordinator callback (#56 slice 6); null before
     * any such emission keeps the unstamped never-expiring behaviour (the
     * provider dedupes same-value resamples before invoking it, so those never
     * renew the stamp). The display age is derived from it at display time
     * below; irrelevant while the actual sides are null.
     */
    actualRoutesObservedAtElapsedMs: Long? = null,
    /**
     * Monotonic stamp (SystemClock.elapsedRealtime) of the newest ACCEPTED
     * engine audio-route report (#831 D2); null before any such report keeps
     * the unstamped legacy display behaviour. Lets the stale-actual rule tell
     * a fresh confirmation from a pre-switch actual sample.
     */
    confirmedAtMs: Long? = null,
    /**
     * Monotonic stamp (SystemClock.elapsedRealtime) of the newest audio-route
     * request dispatch (#831 D2); null before any dispatch keeps legacy.
     */
    requestedAtMs: Long? = null,
    /**
     * Whether the newest ACCEPTED engine report published UNAVAILABLE
     * (playback == null && capture == null) (#831 D2); false keeps legacy.
     */
    engineReportUnavailable: Boolean = false,
    dtmfTyped: String,
    onDtmfDigit: (Char) -> Unit,
    /**
     * Whether the caller-name presentation policy allows the name to show
     * (issue #29 `presentationAllowsIdentity(...).showName`, carried on
     * `call.callerNameAllowsName`). Gates the caller-source badge exactly
     * like the staged caller-source label, and the contact-photo decode.
     * Required (fail-closed): the sole caller passes the carried decision.
     */
    presentationAllowsName: Boolean,
    /**
     * #834: live captions snapshot for the primary call, owned by the
     * coordinator; null = captions off for this call and the region composes
     * nothing. Defaulted so non-call hosts and tests stay unchanged.
     */
    captions: LiveCaptions? = null,
    /** Test seam: UI tests themselves count as an accessibility service. Null = real state. */
    accessibilityAidOverride: Boolean? = null,
    /**
     * Test seam: a fixed rotation-offer state for the video stage. Null = the
     * sensor-driven offer (VideoRotateOffer.kt); the three callbacks below are
     * then unused, and with an override they are where the test records and
     * applies its own machine transitions.
     */
    rotateOfferOverride: RotateOfferState? = null,
    onRotateButtonTap: () -> Unit = {},
    onRotateYes: () -> Unit = {},
    onRotateNo: () -> Unit = {},
    /** Why this call has no captions (#1302); null when it has them or they are off. */
    noCaptions: NoCaptionsReason? = null,
    eventsSink: EvenStevenEventSinkSeam,
    /** How this call is captioned (#834); null while captions are off. */
    captionPlan: CaptionPlan? = null,
    onSlowPhoneCaptions: (SlowPhoneCaptions) -> Unit = {},
    /**
     * #1221: true when the primary SIP call is answered/active without
     * RECORD_AUDIO: the far side cannot hear us and the card says so.
     */
    showMicNotice: Boolean = false,
    /** #1221: allow the microphone (request, or App info when Android no longer asks). */
    onAllowMic: () -> Unit = {},
    /**
     * BT-FIX: the late/lost headset notice state (from the coordinator), or null
     * when no notice is showing. Rendered in the existing notices slot with a
     * "Try headset" button and a polite live region.
     */
    btHeadsetNotice: BluetoothHeadsetNoticePolicy.Notice? = null,
    /** BT-FIX: exact Android status line for the failed/lost More-info (Shri GO 8134588359). */
    btHeadsetStatus: String? = null,
    /** BT-FIX: user tapped "Try headset" -> re-request the Bluetooth audio route. */
    onTryHeadset: () -> Unit = {},
    /** #1477 THREEOPEN fault 3: false on an emergency call hides the button. */
    tryHeadsetAllowed: Boolean = true,
    /**
     * #827: answer/reject the SIM call waiting beside this live SIP call.
     * Defaulted so non-call hosts and tests stay unchanged; InCallActivity
     * wires them to the secondary cellular call.
     */
    onAnswerWaiting: () -> Unit = {},
    onDeclineWaiting: () -> Unit = {},
    /**
     * Issue #1262: false when the primary call's SIP line cannot do video, so the
     * incoming "Answer with video" action must not exist. Defaulted true so
     * non-call hosts and tests stay unchanged.
     */
    answerVideoAllowed: Boolean = true,
    /**
     * Issue #1262: false when the primary call's SIP line cannot do video, so the
     * remote-upgrade banner's Accept action must not exist (Decline stays).
     * Defaulted true so non-call hosts and tests stay unchanged.
     */
    upgradeAcceptAllowed: Boolean = true,
    /**
     * Issue #1262: false when the primary call's SIP line cannot do video, so the
     * in-call video tile (the add-video action) must not exist. Defaulted true so
     * non-call hosts and tests stay unchanged; turning video OFF is always allowed
     * (the caller passes true while local video is on).
     */
    videoTileAllowed: Boolean = true,
    /**
     * #1221 reopen: true when the grant mid-call could not reopen capture
     * (Option B): the notice persists honestly until the call ends instead of
     * claiming sound; card without the Allow button (permission is granted).
     */
    showMicAllowedDead: Boolean = false,
    /** #1249mic words: exact returned reason line under the Option-B card. */
    micDeadReasonLine: String = "",
    /** #1249mic words change: More info dialog text - returned reason or No sound was sent only if none. */
    micDeadMoreReason: String = "",
) {
    val context = LocalContext.current
    val view = LocalView.current
    // #1249mic words blocker 2: the mic cards and the quality line
    // "Your microphone gives no sound..." never show together — only one at
    // a time; a mic card owns the explanation while it is up.
    val micShownProblems =
        callProblems.filterNot { it == CallProblem.MICROPHONE_SILENT && (showMicNotice || showMicAllowedDead) }
    // #845 debug lab: engine-confirmed file-audio state for the in-call badge.
    // The registry can only be populated through the debug-only adb receiver.
    val labAudio by LabAudioRegistry.active.collectAsState()
    var showAudioDialog by remember { mutableStateOf(false) }
    var showZrtpDialog by remember { mutableStateOf(false) }
    var showStatsDialog by remember { mutableStateOf(false) }
    var showMicDeadReasonDialog by remember { mutableStateOf(false) }
    var showStatsDetails by remember { mutableStateOf(false) }
    var qualityToShare by remember { mutableStateOf<CallQualitySummary?>(null) }
    // Issue #489: shown-text dedupe per surface (never floods on recomposition).
    val eventDeduper = remember { EvenStevenTextDeduper() }
    // #489 W2: top-of-stack seen host with this screen's dialog state;
    // InCallActivity registers the base host underneath.
    RegisterLabHost(
        activityName = "org.evensteven.phone.ui.incall.InCallActivity",
        activeTab = { null },
        openDialogs = {
            buildList {
                if (showAudioDialog) add("incall_audio_route_dialog")
                if (showStatsDialog) add("incall_call_stats_dialog")
                if (showZrtpDialog) add("incall_zrtp_dialog")
                if (showKeypad) add("incall_dtmf_keypad")
            }
        },
    )
    var liveStats by remember(call.callId) { mutableStateOf<SipCallStatsSnapshot?>(null) }
    var liveQuality by remember(call.callId) { mutableStateOf<CallQualitySummary?>(null) }
    // #56: show the confirmed playback route when the engine has reported
    // one (requested ?: legacy fallback otherwise), and surface a confirmed
    // capture route that differs from playback (e.g. headset output with
    // the handset microphone) in the route dialog below. Actual Android
    // device state wins over the engine-confirmed value per side; #56 slice 6
    // expires stale observations after the settle window, falling back to the
    // engine-confirmed values. The age below is the observation age at display
    // time: elapsedRealtime now minus the stamp.
    val actualAgeMs = actualRoutesObservedAtElapsedMs?.let { SystemClock.elapsedRealtime() - it }
    val routeDisplay = InCallLogic.reportedRouteDisplay(
        requested = call.requestedAudioRoute,
        confirmedPlayback = call.confirmedAudioRoute,
        confirmedCapture = call.confirmedCaptureAudioRoute,
        legacyFallback = call.audioRoute,
        actualPlayback = actualPlayback,
        actualCapture = actualCapture,
        actualAgeMs = actualAgeMs,
        // #831 D2: the actual stamp itself (elapsedRealtime clock, same base as
        // the report/request stamps) so the pure function can compare sample
        // time against confirmation time without deriving it from the age.
        actualAtMs = actualRoutesObservedAtElapsedMs,
        confirmedAtMs = confirmedAtMs,
        requestedAtMs = requestedAtMs,
        engineReportUnavailable = engineReportUnavailable,
        // #1165: device-truth offered set so an earpiece-less device
        // never displays/reports EARPIECE as the playing route.
        offeredRoutes = call.availableRoutes
    )
    // Issue #29/#30: the keypad (and its compact layout) is effective only
    // while this call can send DTMF (ACTIVE). A keypad requested during
    // RINGING/CONNECTING, or left open across hold/swap, renders nothing.
    val keypadVisible = showKeypad && call.canSendDtmf

    LaunchedEffect(showStatsDialog, call.callId) {
        if (showStatsDialog && call.transportType == CallTransportType.SIP) {
            while (true) {
                liveStats = onLoadSipCallStats(call.callId)
                liveQuality = onLoadCallQuality(call.callId)
                delay(1000L)
            }
        }
    }
    var remoteTextureView by remember { mutableStateOf<TextureView?>(null) }
    var previewTextureView by remember { mutableStateOf<TextureView?>(null) }
    // #1205: measured bottom of the call header and top of the bottom-control deck,
    // root pixels; null until first laid out.
    var screenTopPx by remember { mutableStateOf(0f) }
    var headerBottomPx by remember { mutableStateOf<Float?>(null) }
    var keypadBottomPx by remember { mutableStateOf<Float?>(null) }
    var controlsTopPx by remember { mutableStateOf<Float?>(null) }

    val showVideoStage = InCallLogic.showVideoStage(
        transport = call.transportType,
        phase = call.phase,
        localVideo = call.localVideoEnabled,
        remoteVideo = call.remoteVideoEnabled
    )
    // Issue #631: never keep the remote surface alive for a held or
    // video-off peer; the last frame would freeze on screen (privacy).
    val remoteVideoLive = InCallLogic.remoteVideoActive(call)
    val showRemoteVideoSurface = showVideoStage && remoteVideoLive

    LaunchedEffect(showVideoStage, showRemoteVideoSurface, remoteTextureView, previewTextureView) {
        onBindVideoWindows(
            // Unbind (null) the remote window in the same state emission that
            // hides the surface, so the engine cannot paint another stale frame.
            if (showRemoteVideoSurface) remoteTextureView else null,
            if (showVideoStage) previewTextureView else null
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            onBindVideoWindows(null, null)
        }
    }

    // Media overlay slice: on the video stage the identity header sits on a
    // dark contrast scrim, and the control grid (except mute and hangup)
    // auto-hides after a few idle seconds. Any accessibility aid disables
    // auto-hide: a deck that vanishes for a screen-reader user is a trap.
    val onVideoScrim = InCallLogic.headerOnVideoScrim(showVideoStage)
    val observedAid = rememberAccessibilityAid()
    val a11yEnabled = accessibilityAidOverride ?: observedAid
    var videoMoreOpen by remember(call.callId) { mutableStateOf(false) }
    var captionsEnabled by remember(call.callId) { mutableStateOf(true) }
    var selfViewCorner by rememberSaveable { mutableStateOf(SelfViewCorner.TOP_RIGHT) }
    var controlsVisible by remember { mutableStateOf(true) }
    var controlsInteraction by remember { mutableLongStateOf(0L) }
    val noteControlsInteraction = {
        controlsVisible = true
        controlsInteraction += 1L
    }
    val askSlowPhone = SlowPhonePrompt.visible(
        plan = captionPlan,
        callId = call.callId,
        phase = call.phase,
        hasOtherCall = secondary != null,
        keypadVisible = keypadVisible,
        locked = rememberKeyguardLocked(),
        dismissedCallId = SlowPhonePrompt.dismissedCallId,
    )
    // With a transcript on screen the audio-route control never auto-hides,
    // and whatever is only decoration gives its room to the text.
    val transcript = InCallCaptionsLogic.hasTranscript(captions) && !rememberKeyguardLocked() &&
        !keypadVisible && call.phase != CallPhase.INCOMING && !askSlowPhone
    // Only a connected call fades: while it dials or rings, the progress must stay in view.
    val fadingStage = showVideoStage && call.phase == CallPhase.ACTIVE
    val controlsShown = InCallLogic.controlsPanelVisible(
        fadingStage, a11yEnabled, controlsVisible,
        keypadVisible = keypadVisible, callOnHold = call.isOnHold
    )
    // Rotation offer (video stage only): the screen is held at the shown
    // orientation and the floating offer reacts to the physical one. The
    // sensor glue is disabled when a test fixes the offer state instead.
    val rotateOfferHandle = rememberVideoRotateOffer(
        callId = call.callId, enabled = showVideoStage && !call.isOnHold && rotateOfferOverride == null,
        accessibilityAid = a11yEnabled,
    )
    val rotateOffer = rotateOfferOverride ?: rotateOfferHandle.state
    val effectiveOnRotateButtonTap =
        if (rotateOfferOverride != null) onRotateButtonTap else rotateOfferHandle.onButtonTap
    val effectiveOnRotateYes =
        if (rotateOfferOverride != null) onRotateYes else rotateOfferHandle.onYes
    val effectiveOnRotateNo =
        if (rotateOfferOverride != null) onRotateNo else rotateOfferHandle.onNo
    // The ZRTP code is a key: a new code to compare brings the controls back.
    LaunchedEffect(
        fadingStage, a11yEnabled, controlsInteraction, keypadVisible, call.isOnHold, videoMoreOpen, call.zrtpSasToken
    ) {
        if (InCallLogic.autoHideEligible(fadingStage, a11yEnabled) &&
            !InCallLogic.autoHideSuppressedByMode(keypadVisible, call.isOnHold) &&
            !videoMoreOpen
        ) {
            controlsVisible = true
            delay(CONTROLS_AUTO_HIDE_MS)
            controlsVisible = false
        } else {
            controlsVisible = true
        }
    }

    // Issue #29/#30: the photo decode follows the name presentation; a
    // disallowed name presentation never opens the photo URI.
    val photoBitmap = remember(call.contactPhotoUri, presentationAllowsName) {
        if (presentationAllowsName) {
            call.contactPhotoUri?.let { uriStr ->
                runCatching {
                    context.contentResolver.openInputStream(Uri.parse(uriStr))?.use { stream ->
                        BitmapFactory.decodeStream(stream)?.asImageBitmap()
                    }
                }.getOrNull()
            }
        } else {
            null
        }
    }

    val backgroundModifier = if (isOled) {
        Modifier.background(Color.Black)
    } else {
        Modifier.background(
            Brush.verticalGradient(
                colors = listOf(
                    MaterialTheme.colorScheme.surfaceContainerHigh,
                    MaterialTheme.colorScheme.surface,
                    MaterialTheme.colorScheme.surfaceContainerLowest
                )
            )
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { screenTopPx = it.positionInRoot().y }
            .then(backgroundModifier)
            // A touch anywhere on the video stage (picture, own preview,
            // captions, status, empty space) brings the controls back and
            // restarts their fade timer. Observed on the way down in the
            // Initial pass and never consumed, so children keep their events;
            // showing always wins over hiding, so a tap while shown only
            // restarts the timer and never makes the controls vanish.
            .pointerInput(showVideoStage) {
                if (!showVideoStage) return@pointerInput
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.any { it.changedToDown() }) {
                            noteControlsInteraction()
                        }
                    }
                }
            }
    ) {
        if (showVideoStage) {
            if (showRemoteVideoSurface) {
                // Full-screen remote video surface
                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).also { remoteTextureView = it }
                    },
                    onRelease = { remoteTextureView = null },
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                // Issue #631: the remote picture is off or the call is held.
                // Compose no video surface at all and cover the stage with an
                // opaque background, so no frozen last frame can remain
                // visible; the avatar + "video is off" placeholder is drawn
                // by the content column below.
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .then(backgroundModifier)
                )
            }
            // Subtle top/bottom scrim so overlays remain readable over bright video
            val videoStageLabel = stringResource(R.string.video)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = if (controlsShown) 0.35f else 0f),
                                Color.Transparent,
                                Color.Transparent,
                                Color.Black.copy(alpha = if (controlsShown) 0.35f else 0f)
                            )
                        )
                    )
                    // The stage has no other click action today: a tap only
                    // shows the controls or restarts their auto-hide timer.
                    // TalkBack users get them via the panel, which never hides.
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        videoMoreOpen = false
                        noteControlsInteraction()
                    }
                    .semantics { contentDescription = videoStageLabel }
            )
        }

        if (showVideoStage) {
            VideoCallOverlay(
                call = call,
                controlsShown = controlsShown,
                remoteVideoLive = remoteVideoLive,
                routeDisplay = routeDisplay,
                captions = captions,
                keypadVisible = keypadVisible,
                moreOpen = videoMoreOpen,
                selfViewCorner = selfViewCorner,
                recordingEnabled = recordingEnabled,
                recordingActive = recordingActive,
                canSwap = secondary?.let(::canSwapWith) == true,
                onMoreOpen = { videoMoreOpen = it },
                onCaptionsToggle = { captionsEnabled = it },
                onSelfViewCorner = { selfViewCorner = it },
                captionsEnabled = captionsEnabled,
                onPreviewView = { previewTextureView = it },
                onInteraction = noteControlsInteraction,
                onToggleMute = onToggleMute,
                onAudioRoute = {
                    if (InCallLogic.needsAudioRouteDialog(call.availableRoutes.size)) {
                        showAudioDialog = true
                    } else {
                        onSelectAudioRoute(InCallLogic.nextAudioRoute(routeDisplay.primary))
                    }
                },
                onToggleVideo = onToggleVideo,
                onToggleSelfView = onToggleSelfView,
                selfViewVisible = call.selfViewVisible,
                eventsSink = eventsSink,
                onSwitchCamera = onSwitchCamera,
                onToggleHold = onToggleHold,
                onToggleKeypad = onToggleKeypad,
                onMerge = onMerge,
                onSwap = onSwap,
                onToggleRecording = onToggleRecording,
                onVerifyEncryption = { showZrtpDialog = true },
                onStats = { showStatsDialog = true },
                onHangup = onHangup,
                rotateOffer = rotateOffer,
                onRotateButtonTap = effectiveOnRotateButtonTap,
                onRotateYes = effectiveOnRotateYes,
                onRotateNo = effectiveOnRotateNo,
                onSpareHeight = onSpareHeight,
                status = {
                    CallStatusTimerText(
                        callId = call.callId,
                        phase = call.phase,
                        connectedAtMs = call.connectedAtMs,
                        connectedElapsedMs = call.connectedElapsedMs,
                        textColor = Color.White,
                        eventsSink = eventsSink
                    )
                },
                securityNotice = { ZrtpBanner(call) { showZrtpDialog = true } },
                notices = {
                    // First, and never fading with the controls: same rule as the voice screen (#50).
                    UnencryptedCallBanner(call.protection)
                    VideoUpgradeBanner(call, onRespondVideoUpgrade)
                    if (InCallLogic.shouldShowVideoFailureBanner(call)) {
                        VideoFailureBanner(call.videoFailure, call.videoFailureDetail)
                    }
                    SecondaryCallBanner(secondary, onSwap)
                    // #1477 Shri DECIDED: the headset notice covers the video
                    // overlay too (it had route controls but no notice or Try headset).
                    btHeadsetNotice?.let { notice ->
                        BTHeadsetNoticeBanner(
                            textResId = when (notice) {
                                BluetoothHeadsetNoticePolicy.Notice.CONNECTING ->
                                    R.string.bt_headset_notice_connecting
                                BluetoothHeadsetNoticePolicy.Notice.NOT_CONNECTED ->
                                    R.string.bt_headset_notice_not_connected
                                BluetoothHeadsetNoticePolicy.Notice.LOST ->
                                    R.string.bt_headset_notice_lost
                                BluetoothHeadsetNoticePolicy.Notice.NONE -> R.string.bt_headset_notice_lost
                            },
                            showTryHeadset = notice != BluetoothHeadsetNoticePolicy.Notice.CONNECTING &&
                                AudioRoute.BLUETOOTH in call.availableRoutes && tryHeadsetAllowed,
                            onTryHeadset = onTryHeadset,
                            eventsSink = eventsSink,
                            statusLine = if (notice == BluetoothHeadsetNoticePolicy.Notice.CONNECTING) null else btHeadsetStatus
                        )
                    }
                },
                participants = { ConferenceParticipants(call, secondary, onEndParticipant) },
                keypad = {
                    Text(
                        text = dtmfTyped,
                        style = MaterialTheme.typography.headlineSmall,
                        maxLines = 1,
                        minLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                    InCallDtmfKeypad(
                        onDigit = { ch ->
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            onDtmfDigit(ch)
                        }
                    )
                },
            )
        } else BoxWithConstraints(
            modifier = Modifier.fillMaxSize()
        ) {
            // #678 landscape incoming: the full-screen Answer/Decline controls
            // must stay on-screen and tappable when a call arrives in landscape
            // (short window height). Portrait keeps the spacious layout; active
            // calls are untouched (gate is phase INCOMING).
            val landscapeWindow =
                LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
            val compactIncoming = call.phase == CallPhase.INCOMING &&
                InCallLogic.compactIncomingPresentation(
                    landscape = landscapeWindow,
                    windowHeightDp = maxHeight.value,
                    fontScale = LocalDensity.current.fontScale
                )

            // #966: a phone held sideways has little height above the controls.
            // Keep number and timer on screen: tighter header, no avatar.
            val compactHeader = call.phase != CallPhase.INCOMING &&
                InCallLogic.compactIncomingPresentation(
                    landscape = landscapeWindow,
                    windowHeightDp = maxHeight.value,
                    fontScale = LocalDensity.current.fontScale
                )

            // ES-PEI23 compact landscape incoming warning overlay: the readable
            // chip overlays the top edge (never displaces Answer/Decline); it
            // renders only while that same call rings with a suspicious verdict.
            if (compactIncoming &&
                scamChipVisible(call.scamVerdict, call.phase)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                        .zIndex(10f)
                ) {
                    ScamCallCheckChip(call = call)
                }
            }

        val shortWindow = maxHeight < 600.dp
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = if (compactHeader) 4.dp else if (transcript && shortWindow) 8.dp else 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Outside the scrolling part, so it can never leave the screen (#50).
            UnencryptedCallBanner(call.protection)
            // Not while the video question is open: the line would move its buttons under the finger.
            if (call.transportType == CallTransportType.SIP && !call.incomingVideoOffer) {
                CallProblemLine(micShownProblems.firstOrNull()) { showStatsDialog = true }
            }
            // A call must always be answerable and endable (#1083): the bottom
            // controls are measured first and keep their place; everything
            // above takes the height that is left and scrolls when it does
            // not fit. minHeight keeps the weight spacers working inside it.
            BoxWithConstraints(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    // This area lies over the video stage and its scroll keeps
                    // taps from it, so it brings the hidden controls back itself.
                    .then(
                        if (showVideoStage) {
                            Modifier.pointerInput(Unit) { detectTapGestures { noteControlsInteraction() } }
                        } else {
                            Modifier
                        }
                    )
            ) {
            val infoHeight = maxHeight
            val infoScroll = rememberScrollState()
            // The slow-phone question comes last; on a small window bring it into view.
            LaunchedEffect(askSlowPhone, infoScroll.maxValue) {
                if (askSlowPhone) infoScroll.scrollTo(infoScroll.maxValue)
            }
            InfoWithTranscript(
                height = infoHeight,
                minSecond = if (askSlowPhone) minOf(240.dp, infoHeight) else TRANSCRIPT_MIN_HEIGHT,
                modifier = Modifier.fillMaxWidth().verticalScroll(infoScroll)
            ) {
            CappedFontScale(enabled = compactHeader) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (transcript || askSlowPhone) Modifier else Modifier.heightIn(min = infoHeight)),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Top Line & Quality Badge (SIM vs SIP clearly distinguished).
                // With the transcript showing, the words take the room (#50 banner included).
                if (!transcript) Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(
                        shape = CircleShape,
                        color = if (call.transportType == CallTransportType.CELLULAR) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.secondaryContainer
                        }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = if (call.transportType == CallTransportType.CELLULAR) {
                                    Icons.Rounded.SimCard
                                } else {
                                    Icons.Rounded.AlternateEmail
                                },
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                                tint = if (call.transportType == CallTransportType.CELLULAR) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                }
                            )
                            Spacer(Modifier.width(6.dp))
                            val prefix = if (call.transportType == CallTransportType.CELLULAR) "SIM" else "SIP"
                            Text(
                                text = stringResource(R.string.line_status_format, prefix, call.lineLabel),
                                style = MaterialTheme.typography.labelLarge,
                                color = if (call.transportType == CallTransportType.CELLULAR) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    call.spamListName?.takeIf { call.phase == CallPhase.INCOMING }?.let {
                        Text(
                            text = stringResource(R.string.spam_warning, it),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.testTag("incoming_spam_warning")
                        )
                    }

                    if (!compactIncoming && call.detailBadge.isNotBlank()) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surfaceContainerHighest
                        ) {
                            Text(
                                text = call.detailBadge,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }

                    // #845 debug lab: the engine is feeding this SIP call from a
                    // file instead of the mic. Debug-gated like its only producer;
                    // never shown for SIM calls even if a lab call is running.
                    if (BuildConfig.DEBUG && call.transportType == CallTransportType.SIP && labAudio != null) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            modifier = Modifier.testTag("lab_audio_badge")
                        ) {
                            Text(
                                text = if (labAudio?.recording == true) "LAB AUDIO \u00b7 REC" else "LAB AUDIO",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }

                    if (call.transportType == CallTransportType.SIP && call.mediaEncryption != SipMediaEncryption.NONE) {
                        val isVerified = call.encryptionVerified
                        val encBg = if (isVerified) Color(0xFF1E8E3E) else Color(0xFFE37400)
                        Surface(
                            shape = CircleShape,
                            color = encBg.copy(alpha = 0.22f),
                            modifier = Modifier
                                .clip(CircleShape)
                                .clickable(enabled = call.mediaEncryption == SipMediaEncryption.ZRTP && call.zrtpSasToken.isNotBlank()) {
                                    eventsSink.press(InCallTags.ENCRYPTION_CHIP, before = "verified=$isVerified")
                                    showZrtpDialog = true
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = if (isVerified) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                                    contentDescription = null,
                                    tint = encBg,
                                    modifier = Modifier.size(13.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = call.mediaEncryption.shortLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = encBg
                                )
                            }
                        }
                    }

                    if (call.transportType == CallTransportType.SIP && call.phase != CallPhase.INCOMING) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                            modifier = Modifier
                                .clip(CircleShape)
                                .clickable {
                                    eventsSink.press(InCallTags.STATS, before = "phase=${call.phase.name}")
                                    showStatsDialog = true
                                }
                                .testTag("incall_stats_button")
                        ) {
                            Box(
                                modifier = Modifier.padding(6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Info,
                                    contentDescription = stringResource(R.string.call_stats_title),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }

            // ES-PEI23 ScamCallCheck warning chip: only while that same call
            // rings and the verdict is suspicious. Answer/end leave INCOMING,
            // so the phase gate clears it at once; the verdict rides the
            // callId-bound call info, so the next call starts clean. Compact
            // landscape incoming renders the chip as a top-edge overlay before
            // this column (answer/decline not displaced), so this in-flow chip
            // is skipped there.
            if (!compactIncoming && scamChipVisible(call.scamVerdict, call.phase)) {
                Spacer(Modifier.height(10.dp))
                ScamCallCheckChip(call = call)
            }

                // ZRTP SAS verification prompt banner
                if (call.transportType == CallTransportType.SIP &&
                    call.mediaEncryption == SipMediaEncryption.ZRTP &&
                    call.zrtpSasToken.isNotBlank() &&
                    !call.encryptionVerified &&
                    call.phase == CallPhase.ACTIVE
                ) {
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color(0xFFE37400).copy(alpha = 0.20f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .testTag(InCallTags.ZRTP_BANNER)
                            .clickable {
                                eventsSink.press(InCallTags.ZRTP_BANNER)
                                showZrtpDialog = true
                            }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Rounded.LockOpen,
                                contentDescription = null,
                                tint = Color(0xFFE37400),
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.zrtp_sas_banner, call.zrtpSasToken),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = {
                                eventsSink.press(InCallTags.ZRTP_VERIFY_ACTION)
                                showZrtpDialog = true
                            }) {
                                Text(stringResource(R.string.zrtp_verify_action))
                            }
                        }
                    }
                }

                // Incoming remote video upgrade banner during active audio call
                if (call.transportType == CallTransportType.SIP &&
                    call.phase == CallPhase.ACTIVE &&
                    call.incomingVideoOffer
                ) {
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Rounded.Videocam,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.video_upgrade_request),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = {
                                eventsSink.press(InCallTags.VIDEO_UPGRADE_DECLINE)
                                onRespondVideoUpgrade(false)
                            }) {
                                Text(stringResource(R.string.decline))
                            }
                            if (upgradeAcceptAllowed) {
                            TextButton(onClick = {
                                eventsSink.press(InCallTags.VIDEO_UPGRADE_ANSWER)
                                onRespondVideoUpgrade(true)
                            }) {
                                Text(stringResource(R.string.answer))
                            }
                            }
                        }
                    }
                }

                // Media item (b): camera/display failure or rejected video upgrade.
                if (InCallLogic.shouldShowVideoFailureBanner(call)) {
                    Spacer(Modifier.height(10.dp))
                    VideoFailureBanner(call.videoFailure, call.videoFailureDetail)
                }

                // #827: SIM call waiting beside the live SIP call: its own card
                // over the live call (caller, SIM label, Answer/Reject), never
                // the generic Swap banner. Answering parks SIP; rejecting or
                // the caller giving up leaves the live call untouched.
                val secondaryCall = secondary
                if (InCallLogic.showsSimCallWaitingCard(call.transportType, call.phase, secondaryCall)) {
                    val waitingInfo = secondaryCall!!
                    Spacer(Modifier.height(12.dp))
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .testTag("incall_call_waiting_card")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.SimCard,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                val waitingInfoPeer = rememberPeer(waitingInfo)
                                Text(
                                    text = waitingInfoPeer.titleOrUnknown(),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                SentNameLine(waitingInfoPeer)
                                PersonalLabelLine(waitingInfoPeer)
                                Text(
                                    text = stringResource(R.string.call_waiting),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                Text(
                                    text = stringResource(
                                        R.string.line_status_format,
                                        stringResource(R.string.sim_badge),
                                        waitingInfo.lineLabel
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                            TextButton(
                                onClick = {
                                    eventsSink.press(InCallTags.CALL_WAITING_DECLINE)
                                    onDeclineWaiting()
                                },
                                modifier = Modifier.testTag(InCallTags.CALL_WAITING_DECLINE)
                            ) {
                                Text(stringResource(R.string.decline))
                            }
                            TextButton(
                                onClick = {
                                    eventsSink.press(InCallTags.CALL_WAITING_ANSWER)
                                    onAnswerWaiting()
                                },
                                modifier = Modifier.testTag(InCallTags.CALL_WAITING_ANSWER)
                            ) {
                                Text(stringResource(R.string.answer))
                            }
                        }
                    }
                }

                // Secondary / Held Call Banner (Swap / Merge)
                if (!InCallLogic.showsSimCallWaitingCard(
                        call.transportType, call.phase, secondaryCall
                    ) && InCallLogic.showsSecondaryBanner(secondaryCall)) {
                    val secondaryInfo = secondaryCall!!
                    Spacer(Modifier.height(12.dp))
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .testTag(InCallTags.SECONDARY_BANNER)
                            .clickable(enabled = canSwapWith(secondaryInfo, call.phase)) {
                                eventsSink.press(InCallTags.SECONDARY_BANNER, before = "phase=${secondaryInfo.phase.name}")
                                onSwap()
                            }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                val secondaryInfoPeer = rememberPeer(secondaryInfo)
                                Text(
                                    text = secondaryInfoPeer.titleOrUnknown(),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                SentNameLine(secondaryInfoPeer)
                                PersonalLabelLine(secondaryInfoPeer)
                                Text(
                                    text = stringResource(
                                        R.string.line_status_format,
                                        stringResource(callPhaseLabelRes(secondaryInfo.phase.labelKey)),
                                        secondaryInfo.lineLabel
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (canSwapWith(secondaryInfo, call.phase)) TextButton(onClick = {
                                eventsSink.press(InCallTags.SECONDARY_SWAP, before = "phase=${secondaryInfo.phase.name}")
                                onSwap()
                            }) {
                                Icon(Icons.Rounded.SwapCalls, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.swap))
                            }
                        }
                    }
                }

                LocalContext.current.screeningNotice(call)?.let { notice ->
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.testTag("in_call_screening_notice")
                    ) {
                        Text(
                            text = notice,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                        )
                    }
                }

                // #1221: SIP call answered/active without RECORD_AUDIO — the far
                // side cannot hear us and nothing else on screen says so. Card in
                // the header banner family (screening-notice slot precedent);
                // inside the scroll header it is counted by the spare-height
                // accounting automatically. State-derived: no dismiss, clears by
                // itself when the permission comes back and the reopen's sound
                // proof lands (#1249mic: Invoked alone never clears it).
                // Shri-approved wording (#1249mic words); denied wording shows
                // ONLY while really denied, never while the mic restarts.
                if (showMicNotice) {
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.testTag(InCallTags.MIC_NOTICE)
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = stringResource(R.string.mic_missing_notice_title),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                            Text(
                                text = stringResource(R.string.mic_missing_notice_body),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                textAlign = TextAlign.Center
                            )
                            Text(
                                text = stringResource(R.string.mic_missing_notice_reason),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                textAlign = TextAlign.Center
                            )
                            TextButton(
                                onClick = {
                                    onAllowMic()
                                    eventsSink.press(InCallTags.MIC_NOTICE_ALLOW)
                                },
                                modifier = Modifier.testTag(InCallTags.MIC_NOTICE_ALLOW)
                            ) {
                                Text(stringResource(R.string.mic_missing_notice_allow))
                            }
                        }
                    }
                }

                // BT-FIX: late/lost headset notice in the existing notices slot.
                // One line, "Try headset" re-requests the route; never the
                // loudspeaker. ffbb5dba: both failed and lost carry Try headset,
                // connecting does not. The one-shot alert is the coordinator's.
                btHeadsetNotice?.let { notice ->
                    Spacer(Modifier.height(10.dp))
                    BTHeadsetNoticeBanner(
                        textResId = when (notice) {
                            BluetoothHeadsetNoticePolicy.Notice.CONNECTING ->
                                R.string.bt_headset_notice_connecting
                            BluetoothHeadsetNoticePolicy.Notice.NOT_CONNECTED ->
                                R.string.bt_headset_notice_not_connected
                            BluetoothHeadsetNoticePolicy.Notice.LOST ->
                                R.string.bt_headset_notice_lost
                            BluetoothHeadsetNoticePolicy.Notice.NONE -> R.string.bt_headset_notice_lost
                        },
                        showTryHeadset = notice != BluetoothHeadsetNoticePolicy.Notice.CONNECTING &&
                            AudioRoute.BLUETOOTH in call.availableRoutes && tryHeadsetAllowed,
                        onTryHeadset = onTryHeadset,
                        eventsSink = eventsSink,
                        statusLine = if (notice == BluetoothHeadsetNoticePolicy.Notice.CONNECTING) null else btHeadsetStatus
                    )
                }

                // #1221 reopen Option B: granted mid-call but the capture reopen
                // was refused, or the reopen lever ran without counted sound
                // (#1249mic dead flow) — the notice does NOT clear on grant; it
                // persists honestly until the call ends. Shri-approved wording
                // (#1249mic words): ONLY while no sound really goes out, never
                // when the only reason is a call ended; trigger/buttons not yet
                // Shri-approved.
                if (showMicAllowedDead) {
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.testTag(InCallTags.MIC_NOTICE)
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = stringResource(R.string.mic_allowed_dead_title),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                            Text(
                                text = stringResource(R.string.mic_allowed_dead_body),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                textAlign = TextAlign.Center
                            )
                            if (micDeadReasonLine.isNotEmpty()) {
                                Text(
                                    text = micDeadReasonLine,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    textAlign = TextAlign.Center
                                )
                            }
                            TextButton(
                                onClick = {
                                    showMicDeadReasonDialog = true
                                    eventsSink.press(InCallTags.MIC_NOTICE_MORE)
                                },
                                modifier = Modifier.testTag(InCallTags.MIC_NOTICE_MORE)
                            ) {
                                Text(stringResource(R.string.mic_allowed_dead_more))
                            }
                        }
                    }
                }
                if (showMicDeadReasonDialog) {
                    AlertDialog(
                        onDismissRequest = { showMicDeadReasonDialog = false },
                        title = { Text(stringResource(R.string.mic_allowed_dead_title)) },
                        text = {
                            Text(
                                text = micDeadMoreReason,
                                style = MaterialTheme.typography.bodyMedium,
                                textAlign = TextAlign.Center
                            )
                        },
                        confirmButton = {
                            TextButton(
                                onClick = { showMicDeadReasonDialog = false },
                                modifier = Modifier.testTag("incall_mic_more_reason_close")
                            ) { Text(stringResource(R.string.close)) }
                        }
                    )
                }

                Spacer(
                    Modifier.height(
                        if (compactHeader) 2.dp else if (keypadVisible || compactIncoming || transcript) 8.dp else 28.dp
                    )
                )

                // Caller Identity (compacts cleanly when DTMF keypad is open on small screens)
                val peer = rememberPeer(call)
                // A carrier's caller ID is labelled below, so its badge never marks the number.
                val callerBadge = (InCallLogic.callerSourceBadge(call, presentationAllowsName)
                    ?: InCallLogic.sipSavedContactBadge(call, peer, presentationAllowsName))
                    ?.takeUnless { it == CallerSourceBadge.NETWORK && peer.title != call.remoteName }
                IdentityScrim(onVideo = onVideoScrim) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = peer.titleOrUnknown(),
                            style = if (keypadVisible || transcript || compactHeader) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineLarge,
                            fontWeight = FontWeight.Normal,
                            textAlign = TextAlign.Center,
                            maxLines = if (keypadVisible || compactIncoming || transcript || compactHeader) 1 else 2,
                            overflow = TextOverflow.Ellipsis,
                            color = if (onVideoScrim) Color.White else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (callerBadge != null) {
                            Spacer(Modifier.width(6.dp))
                            Icon(
                                imageVector = callerSourceBadgeIcon(callerBadge),
                                // Spoken provenance (issue #37): a saved contact is not
                                // the same claim as a caller/network-supplied name.
                                // NUMBER is gated off by callerSourceBadge today; its
                                // description reuses the dialpad string if that changes.
                                contentDescription = stringResource(
                                    when (callerBadge) {
                                        CallerSourceBadge.CONTACT -> R.string.caller_source_contact
                                        CallerSourceBadge.NETWORK -> R.string.caller_source_network
                                        CallerSourceBadge.NUMBER -> R.string.dialpad_desc
                                    }
                                ),
                                tint = if (onVideoScrim) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(if (keypadVisible) 20.dp else 24.dp)
                            )
                        }
                    }
                }

                if (peer.sentName != null) {
                    IdentityScrim(onVideo = onVideoScrim) {
                        SentNameLine(peer, if (onVideoScrim) Color.White else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (peer.personalLabel != null) {
                    IdentityScrim(onVideo = onVideoScrim) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            PersonalLabelLine(
                                peer,
                                if (onVideoScrim) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                                numberDrawn = !keypadVisible && !compactIncoming && !transcript
                            )
                        }
                    }
                }

                val conferenceSummary = conferenceParticipantSummary(call)
                if (conferenceSummary != null) {
                    Spacer(Modifier.height(6.dp))
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHighest
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Person,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = pluralStringResource(R.plurals.conference_call, conferenceSummary.liveCount, conferenceSummary.liveCount),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                peerConferenceControls(call, secondary).forEach { control ->
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = control.label ?: stringResource(R.string.history_unknown),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        TextButton(
                            onClick = {
                                eventsSink.press(InCallTags.PARTICIPANT_HANGUP, before = "canEnd=${control.canEnd}")
                                onEndParticipant(control.callId)
                            },
                            enabled = control.canEnd
                        ) {
                            Text(stringResource(R.string.hangup))
                        }
                    }
                }
                // Issue #60 recording tile: visible only while recording is
                // active or currently startable; starting goes through an explicit
                // consent dialog in InCallActivity (#60); stopping is immediate.
                if (recordingActive || recordingEnabled) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (recordingActive) {
                            // Visible text itself is the recording announcement;
                            // no stateDescription (it would repeat the same words).
                            Text(
                                text = stringResource(R.string.recording_active),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.error
                            )
                            Spacer(Modifier.width(8.dp))
                        }
                        val recordingToggleStateDesc = stringResource(
                            if (recordingActive) R.string.access_state_on else R.string.access_state_off
                        )
                        TextButton(
                            onClick = {
                                eventsSink.press(
                                    InCallTags.RECORDING,
                                    before = "active=$recordingActive;enabled=$recordingEnabled"
                                )
                                onToggleRecording()
                            },
                            enabled = recordingActive || recordingEnabled,
                            modifier = Modifier.testTag("incall_recording_button")
                                .semantics(mergeDescendants = true) {
                                    stateDescription = recordingToggleStateDesc
                                }
                        ) {
                            Text(
                                stringResource(
                                    if (recordingActive) R.string.recording_stop
                                    else R.string.recording_start
                                )
                            )
                        }
                    }
                }

                val savedNumber = peer.number
                if (!keypadVisible && !compactIncoming && !transcript && savedNumber != null) {
                    Spacer(Modifier.height(4.dp))
                    IdentityScrim(onVideo = onVideoScrim) {
                        Text(
                            text = savedNumber,
                            style = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Ltr),
                            color = if (onVideoScrim) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Spacer(Modifier.height(if (compactHeader) 0.dp else if (keypadVisible) 4.dp else 8.dp))

                // Isolated timer composable so 500ms ticks don't recompose avatar/controls
                IdentityScrim(onVideo = onVideoScrim) {
                    CallStatusTimerText(
                        callId = call.callId,
                        phase = call.phase,
                        connectedAtMs = call.connectedAtMs,
                        connectedElapsedMs = call.connectedElapsedMs,
                        textColor = if (onVideoScrim) Color.White else null
                    ,
                        eventsSink = eventsSink
                    )
                }
                // #1205: zero-height marker at the bottom of the call header; the
                // own-camera preview is placed from this measured edge, never a
                // fixed number, so banners and the problem line cannot push it
                // onto header text or buttons.
                Spacer(
                    Modifier
                        .fillMaxWidth()
                        .height(0.dp)
                        .onGloballyPositioned { coords ->
                            headerBottomPx = coords.positionInRoot().y
                        }
                )

                if (!keypadVisible) {
                    if (transcript) {
                        // No avatar and no flexible gap: the text takes the room.
                    } else if (compactIncoming || askSlowPhone) {
                        // #834 slow-phone question: its text needs the avatar's room too.
                        // #678 landscape incoming: drop the pulsing avatar (the same
                        // weight-only placeholder the live-video stage uses) so the
                        // full-screen Answer/Decline controls below stay on-screen.
                        Spacer(Modifier.weight(1f))
                    } else if (compactHeader || (showVideoStage && remoteVideoLive)) {
                        SpareHeightSpacer(call.phase, parts = 1, onSpareHeight)
                    } else {
                        SpareHeightSpacer(call.phase, parts = 2, onSpareHeight)

                        // Centered Pixel Avatar with subtle pulsing ring while connecting/ringing
                        val isPulsing = InCallLogic.isPulsingPhase(call.phase)
                        val pulseTransition = rememberInfiniteTransition(label = "ringPulse")
                        val pulseScale by pulseTransition.animateFloat(
                            initialValue = 1f,
                            targetValue = if (isPulsing) 1.14f else 1f,
                            animationSpec = infiniteRepeatable(
                                animation = tween(durationMillis = 1000),
                                repeatMode = RepeatMode.Reverse
                            ),
                            label = "pulseScale"
                        )

                        Box(contentAlignment = Alignment.Center) {
                            if (isPulsing) {
                                Box(
                                    modifier = Modifier
                                        .size(156.dp)
                                        .scale(pulseScale)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f))
                                )
                            }
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.primaryContainer,
                                modifier = Modifier.size(136.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    if (photoBitmap != null) {
                                        Image(
                                            bitmap = photoBitmap,
                                            contentDescription = null,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.fillMaxSize()
                                        )
                                    } else {
                                        val letterInitial = InCallLogic.avatarInitial(peer.title)
                                        if (letterInitial != null) {
                                            Text(
                                                text = letterInitial,
                                                fontSize = 54.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = MaterialTheme.colorScheme.onPrimaryContainer
                                            )
                                        } else {
                                            Icon(
                                                imageVector = Icons.Rounded.Person,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                                modifier = Modifier.size(64.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Issue #631: remote video is off or the call is held -
                        // say so under the avatar instead of leaving a frozen frame.
                        if (showVideoStage) {
                            Spacer(Modifier.height(12.dp))
                            Text(
                                text = stringResource(R.string.in_call_remote_video_off),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("incall_remote_video_off")
                            )
                        }

                        Spacer(Modifier.weight(1f))
                    }
                } else {
                    Spacer(Modifier.height(12.dp))
                    // In-call DTMF Keypad Overlay
                    // Issue #749: the entry strip keeps its line even when empty.
                    // It used to be inserted on the first accepted digit, which
                    // pushed the whole keypad down one text line mid-call; taps at
                    // fixed coordinates then hit the row above the intended key
                    // (S20 evidence decodes exactly the one-row-up map: 7,0 -> 78,
                    // 1,2 -> 1, 1..9,0,*,# -> 1123456879). Reserving the line keeps
                    // the keypad geometry stable for the whole call.
                    Text(
                        text = dtmfTyped,
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        minLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                    InCallDtmfKeypad(
                        onDigit = { ch ->
                            // Issue #489: one press event per DTMF key, digit never included.
                            InCallEventSites.pressDtmf(eventsSink.dispatcher)
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            onDtmfDigit(ch)
                        }
                    )
                    // #1205: the keypad's keys are buttons too; keep the preview
                    // below them while the keypad is open.
                    Spacer(
                        Modifier
                            .fillMaxWidth()
                            .height(0.dp)
                            .onGloballyPositioned { coords ->
                                keypadBottomPx = coords.positionInRoot().y
                            }
                    )
                    Spacer(Modifier.weight(1f))
                }

                // #834: live captions region (DESIGN-C 2.2) - inside the deck's
                // vertical flow, after the keypad block and before the controls.
                // Composes nothing when captions are off for this call.
                if (!transcript && !askSlowPhone) {
                    InCallCaptions(captions = captions, near = captionPlan?.near ?: NearCaptions.LIVE, noCaptions = noCaptions)
                }
            }
            }
            if (askSlowPhone) {
                // #834: gets the height the info leaves and scrolls its own text, so it
                // can never push hang-up or mute off the screen.
                Box(contentAlignment = Alignment.BottomCenter) {
                    SlowPhoneCaptionsCard(
                        onChoose = onSlowPhoneCaptions,
                        onDismiss = { SlowPhonePrompt.dismiss(call.callId) },
                    )
                }
            }
            if (transcript) {
                TranscriptSlot(onSpareHeight) {
                    InCallCaptions(
                        captions = captions,
                        near = captionPlan?.near ?: NearCaptions.LIVE,
                        listMaxHeight = Dp.Infinity,
                    )
                }
            }
            }
            }

            // ================= BOTTOM CONTROLS (PIXEL MATERIAL YOU) =================
            if (call.phase == CallPhase.INCOMING) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 20.dp)
                        .then(
                            // #678 landscape incoming: belt-and-braces scroll for
                            // windows too short even for the compact presentation.
                            if (compactIncoming) Modifier.verticalScroll(rememberScrollState()) else Modifier
                        ),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (call.transportType == CallTransportType.SIP && call.incomingVideoOffer && answerVideoAllowed) {
                        Button(
                            onClick = {
                                eventsSink.press(InCallTags.ANSWER_VIDEO, before = "phase=${call.phase.name}")
                                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                onAnswerVideo()
                            },
                            shape = RoundedCornerShape(32.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(if (compactIncoming) 48.dp else 58.dp)
                                .testTag("incall_answer_video_button")
                        ) {
                            Icon(Icons.Rounded.Videocam, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                stringResource(R.string.answer_with_video),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Button(
                            onClick = {
                                eventsSink.press(InCallTags.DECLINE, before = "phase=${call.phase.name}")
                                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                onDecline()
                            },
                            shape = RoundedCornerShape(32.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFFD93025),
                                contentColor = Color.White
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(if (compactIncoming) 52.dp else 64.dp)
                                .testTag("incall_decline_button")
                        ) {
                            Icon(Icons.Rounded.CallEnd, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            CappedFontScale {
                                Text(
                                    stringResource(R.string.decline),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        Button(
                            onClick = {
                                eventsSink.press(InCallTags.ANSWER, before = "phase=${call.phase.name}")
                                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                onAnswer()
                            },
                            shape = RoundedCornerShape(32.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF1E8E3E),
                                contentColor = Color.White
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(if (compactIncoming) 52.dp else 64.dp)
                                .testTag("incall_answer_button")
                        ) {
                            Icon(Icons.Rounded.Call, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            CappedFontScale {
                                Text(
                                    stringResource(R.string.answer),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            } else {
                // Pixel-style rounded control deck
                Surface(
                    shape = RoundedCornerShape(32.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .fillMaxWidth()
                        // #1205: top edge of the bottom controls, so the own-camera
                        // preview can never be pushed onto them.
                        .onGloballyPositioned { coords ->
                            controlsTopPx = coords.positionInRoot().y
                        }
                        // Hidden-state marker (only while the auto-hide grid is
                        // gone; mute and hangup stay on screen).
                        .then(
                            if (!controlsShown) Modifier.testTag("incall_controls_hidden")
                            else Modifier
                        )
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = if (transcript || shortWindow) 8.dp else 18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        // Tiles give way first; the hang-up button never does.
                        Column(
                            modifier = Modifier
                                .weight(1f, fill = false)
                                // Short window: the first row of tiles (mute, audio route)
                                // and, when nothing needs the room, the top of the next
                                // row as a hint that the tiles scroll.
                                .then(
                                    if (shortWindow) {
                                        Modifier.heightIn(max = if (transcript || keypadVisible) 88.dp else 108.dp)
                                    } else {
                                        Modifier
                                    }
                                )
                                .verticalScroll(rememberScrollState())
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.Top
                            ) {
                                if (controlsShown) {
                                    PixelControlTile(
                                        icon = Icons.Rounded.Dialpad,
                                        label = stringResource(R.string.keypad),
                                        active = keypadVisible,
                                        // Issue #29/#30: no dead keys — the keypad opens
                                        // only while the call can send DTMF (ACTIVE).
                                        enabled = call.canSendDtmf,
                                        stateDescription = stringResource(
                                            if (keypadVisible) R.string.access_state_on else R.string.access_state_off
                                        ),
                                        testTag = "incall_keypad",
                                        onClick = {
                                            noteControlsInteraction()
                                            onToggleKeypad()
                                        }
                                    ,
                                        eventsSink = eventsSink
                                    )
                                }
                                // Mute is always visible, even when the rest of the grid
                                // auto-hides: a video call must stay silenceable.
                                PixelControlTile(
                                    icon = if (call.isMuted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                                    label = stringResource(R.string.mute),
                                    active = call.isMuted,
                                    stateDescription = stringResource(
                                        if (call.isMuted) R.string.access_state_on else R.string.access_state_off
                                    ),
                                    testTag = "incall_mute",
                                    onClick = {
                                        noteControlsInteraction()
                                        onToggleMute()
                                    }
                                ,
                                    eventsSink = eventsSink
                                )
                                if (controlsShown) {
                                    PixelControlTile(
                                        icon = audioRouteIcon(routeDisplay.primary),
                                        label = stringResource(audioRouteLabelRes(routeDisplay.primary.labelKey)),
                                        active = routeDisplay.primary != AudioRoute.EARPIECE,
                                        // #56 slice 2: while the requested playback
                                        // route is still unconfirmed/unobserved the
                                        // tile tells TalkBack the change is pending;
                                        // otherwise null keeps the exact old shape.
                                        stateDescription = if (routeDisplay.pending) {
                                            stringResource(R.string.audio_route_pending)
                                        } else {
                                            null
                                        },
                                        testTag = "incall_audio_route",
                                        onClick = {
                                            noteControlsInteraction()
                                            if (InCallLogic.needsAudioRouteDialog(call.availableRoutes.size)) {
                                                showAudioDialog = true
                                            } else {
                                                onSelectAudioRoute(InCallLogic.nextAudioRoute(routeDisplay.primary, call.availableRoutes))
                                            }
                                        }
                                    ,
                                        eventsSink = eventsSink
                                    )
                                    // Issue #29/#30: hold/resume and merge are independent
                                    // controls. Mergeable calls must still offer hold
                                    // (previously the merge tile replaced it); tiles
                                    // share the row by weight, so both fit.
                                    if (call.canMerge) {
                                        PixelControlTile(
                                            icon = Icons.AutoMirrored.Rounded.CallMerge,
                                            label = stringResource(R.string.merge),
                                            active = false,
                                            testTag = "incall_merge",
                                            onClick = {
                                                noteControlsInteraction()
                                                onMerge()
                                            }
                                        ,
                                            eventsSink = eventsSink
                                        )
                                    }
                                    PixelControlTile(
                                        icon = if (call.isOnHold) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                                        label = stringResource(if (call.isOnHold) R.string.resume else R.string.hold),
                                        active = call.isOnHold,
                                        enabled = call.canToggleHold,
                                        testTag = "incall_hold",
                                        onClick = {
                                            noteControlsInteraction()
                                            onToggleHold()
                                        }
                                    ,
                                        eventsSink = eventsSink
                                    )
                                }
                            }

                            if (controlsShown && call.transportType == CallTransportType.SIP) {
                                Spacer(Modifier.height(12.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    verticalAlignment = Alignment.Top
                                ) {
                                    if (videoTileAllowed) {
                                        PixelControlTile(
                                            icon = if (call.localVideoEnabled) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff,
                                            label = stringResource(R.string.video),
                                            active = call.localVideoEnabled,
                                            enabled = call.phase == CallPhase.ACTIVE || call.phase == CallPhase.CONNECTING,
                                            stateDescription = stringResource(
                                                if (call.localVideoEnabled) R.string.access_state_on else R.string.access_state_off
                                            ),
                                            testTag = "incall_video",
                                            onClick = {
                                                noteControlsInteraction()
                                                onToggleVideo()
                                            }
                                            ,
                                            eventsSink = eventsSink
                                        )
                                    } else {
                                        // #1262 planner change (3): the row keeps its
                                        // geometry when the video tile is absent; the tile
                                        // is weight(1f), so the placeholder matches that flex.
                                        Spacer(Modifier.weight(1f))
                                    }
                                    if (InCallLogic.shouldShowSwitchCameraTile(call)) {
                                        PixelControlTile(
                                            icon = Icons.Rounded.Cameraswitch,
                                            label = stringResource(R.string.switch_camera),
                                            active = false,
                                            testTag = "incall_switch_camera_tile",
                                            onClick = {
                                                noteControlsInteraction()
                                                onSwitchCamera()
                                            }
                                        ,
                                            eventsSink = eventsSink
                                        )
                                    } else {
                                        Spacer(Modifier.weight(1f))
                                    }
                                    Spacer(Modifier.weight(2f))
                                }
                            }
                        }

                        Spacer(Modifier.height(if (transcript || shortWindow) 8.dp else if (controlsShown) 18.dp else 10.dp))

                        // Iconic Pixel Red Pill Hang-Up Button (always visible)
                        Button(
                            onClick = {
                                noteControlsInteraction()
                                eventsSink.press(
                                    InCallTags.HANGUP,
                                    before = "phase=${call.phase.name};conference=${call.isConference}"
                                )
                                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                onHangup()
                            },
                            shape = RoundedCornerShape(32.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFFD93025),
                                contentColor = Color.White
                            ),
                            modifier = Modifier
                                .fillMaxWidth(0.56f)
                                .height(60.dp)
                                .testTag("incall_hangup_button")
                        ) {
                            Icon(
                                Icons.Rounded.CallEnd,
                                contentDescription = stringResource(R.string.hangup),
                                modifier = Modifier.size(28.dp)
                            )
                        }
                    }
                }
            }
        }
        }
    }

    if (showZrtpDialog && call.zrtpSasToken.isNotBlank()) {
        // Issue #489: dialog shown event from an effect, never from composition.
        // Body text only (static explanation); the SAS token itself is not emitted.
        val zrtpTitle = stringResource(R.string.zrtp_dialog_title)
        val zrtpBody = stringResource(R.string.zrtp_dialog_body)
        LaunchedEffect(showZrtpDialog, zrtpTitle) {
            InCallEventSites.textShown(
                eventsSink.dispatcher, eventDeduper, "zrtp_dialog", "dialog",
                "$zrtpTitle: $zrtpBody"
            )
        }
        AlertDialog(
            onDismissRequest = { showZrtpDialog = false },
            icon = {
                Icon(
                    imageVector = if (call.encryptionVerified) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                    contentDescription = null
                )
            },
            title = { Text(stringResource(R.string.zrtp_dialog_title)) },
            text = {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(R.string.zrtp_dialog_body),
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center
                    )
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Text(
                            text = call.zrtpSasToken,
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 4.sp,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp)
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        eventsSink.press(
                            InCallTags.ZRTP_DIALOG_CONFIRM,
                            before = "verified=${call.encryptionVerified}"
                        )
                        onVerifyZrtp(true)
                        showZrtpDialog = false
                    }
                ) {
                    Text(stringResource(R.string.zrtp_verify_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        eventsSink.press(
                            InCallTags.ZRTP_DIALOG_REJECT,
                            before = "verified=${call.encryptionVerified}"
                        )
                        onVerifyZrtp(false)
                        showZrtpDialog = false
                    }
                ) {
                    Text(stringResource(R.string.zrtp_verify_reject))
                }
            }
        )
    }

    if (showStatsDialog && call.transportType == CallTransportType.SIP) {
        val st = liveStats
        // Issue #489: stable, non-personal summary only - the peer SIP URI and
        // Call-ID shown in the dialog are deliberately never emitted, and the
        // per-second counter churn is deduped by the stable field set.
        val statsTitle = stringResource(R.string.call_stats_title)
        LaunchedEffect(showStatsDialog, st != null) {
            if (st != null) {
                InCallEventSites.textShown(
                    eventsSink.dispatcher, eventDeduper, "stats_dialog", "dialog",
                    "$statsTitle: codec=${st.audioCodec};enc=${st.encryption};video=${st.videoCodec}"
                )
            }
        }
        AlertDialog(
            onDismissRequest = { showStatsDialog = false },
            icon = { Icon(Icons.Rounded.Info, contentDescription = null) },
            title = { Text(stringResource(R.string.quality_title)) },
            text = {
                if (st == null) {
                    Text(
                        text = stringResource(R.string.call_stats_unavailable),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        liveQuality?.let { CallQualityVerdict(it, micShownProblems) }
                        TextButton(
                            onClick = { showStatsDetails = !showStatsDetails },
                            modifier = Modifier.testTag("incall_quality_details")
                        ) { Text(stringResource(R.string.quality_details)) }
                        if (!showStatsDetails) return@Column
                        liveQuality?.let { CallQualityScore(it) }
                        if (st.remotePeer.isNotBlank()) {
                            CallStatRow(stringResource(R.string.call_stats_peer), st.remotePeer)
                        }
                        if (st.sipCallId.isNotBlank()) {
                            CallStatRow("Call-ID", st.sipCallId)
                        }
                        val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
                        val decimal = java.text.NumberFormat.getNumberInstance(locale).apply {
                            minimumFractionDigits = 1
                            maximumFractionDigits = 1
                        }
                        val integer = java.text.NumberFormat.getIntegerInstance(locale)
                        val percent = java.text.NumberFormat.getPercentInstance(locale).apply {
                            minimumFractionDigits = 1
                            maximumFractionDigits = 1
                        }
                        val codecText = if (st.audioSampleRateHz > 0) {
                            "${st.audioCodec} (${st.audioSampleRateHz} Hz)"
                        } else st.audioCodec
                        CallStatRow(stringResource(R.string.call_stats_audio), codecText)
                        if (st.videoCodec.isNotBlank()) {
                            CallStatRow(stringResource(R.string.call_stats_video), st.videoCodec)
                        }
                        CallStatRow(stringResource(R.string.media_encryption_label), st.encryption)
                        CallStatRow(
                            "RX",
                            stringResource(
                                R.string.call_stats_traffic,
                                decimal.format(st.downloadKbps),
                                integer.format(st.packetsRecv),
                                percent.format(st.lossRateRxPercent / 100.0)
                            )
                        )
                        CallStatRow(
                            "TX",
                            stringResource(
                                R.string.call_stats_traffic,
                                decimal.format(st.uploadKbps),
                                integer.format(st.packetsSent),
                                percent.format(st.lossRateTxPercent / 100.0)
                            )
                        )
                        if (st.discardedPackets > 0) {
                            CallStatRow(stringResource(R.string.call_stats_discarded), integer.format(st.discardedPackets))
                        }
                        CallStatRow(stringResource(R.string.call_stats_jitter), String.format(locale, "%.1f ms", st.jitterMs))
                        CallStatRow("RTT", String.format(locale, "%.1f ms", st.roundTripMs))
                        st.videoStream?.let { video ->
                            CallStatRow(
                                stringResource(R.string.call_stats_video) + " RX",
                                stringResource(
                                    R.string.call_stats_traffic,
                                    decimal.format(video.downloadKbps),
                                    integer.format(video.packetsReceived),
                                    percent.format(video.lossRxPercent / 100.0)
                                )
                            )
                            CallStatRow(
                                stringResource(R.string.call_stats_video) + " TX",
                                stringResource(
                                    R.string.call_stats_traffic,
                                    decimal.format(video.uploadKbps),
                                    integer.format(video.packetsSent),
                                    percent.format(video.lossTxPercent / 100.0)
                                )
                            )
                            video.receivedSize?.let { (width, height) ->
                                CallStatRow(
                                    stringResource(R.string.quality_you_see),
                                    "$width × $height, ${decimal.format(video.receivedFps ?: 0f)} fps"
                                )
                            }
                            video.flow?.let {
                                CallStatRow(
                                    stringResource(R.string.quality_frozen_time),
                                    stringResource(R.string.quality_seconds, decimal.format(it.frozenMs / 1000.0))
                                )
                            }
                        }
                    }
                }
            },
            dismissButton = {
                liveQuality?.let { quality ->
                    TextButton(
                        onClick = { qualityToShare = quality },
                        modifier = Modifier.testTag("incall_quality_share")
                    ) { Text(stringResource(R.string.quality_share)) }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        eventsSink.press(InCallTags.STATS_DIALOG_CLOSE)
                        showStatsDialog = false
                    },
                    modifier = Modifier.testTag("incall_call_stats_close")
                ) {
                    Text(stringResource(R.string.close))
                }
            }
        )
    }

    qualityToShare?.let { CallQualityReportDialog(it) { qualityToShare = null } }

    if (showAudioDialog) {
        val audioTitle = stringResource(R.string.audio_route_title)
        LaunchedEffect(showAudioDialog, audioTitle) {
            InCallEventSites.textShown(
                eventsSink.dispatcher, eventDeduper, "audio_dialog", "dialog", audioTitle
            )
        }
        AlertDialog(
            onDismissRequest = { showAudioDialog = false },
            title = { Text(stringResource(R.string.audio_route_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    call.availableRoutes.forEach { route ->
                        val selected = route == routeDisplay.primary
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (selected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .clickable {
                                    eventsSink.press(
                                        InCallTags.AUDIO_ROUTE_ROW,
                                        before = "route=${route.name};selected=$selected"
                                    )
                                    onSelectAudioRoute(route)
                                    showAudioDialog = false
                                }
                                .testTag("incall_audio_route_option_" + route.name.lowercase())
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(audioRouteIcon(route), contentDescription = null)
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    text = stringResource(audioRouteLabelRes(route.labelKey)),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                )
                            }
                        }
                    }
                    // #56: a confirmed capture route different from playback
                    // (mixed route, e.g. headset "Bluetooth" output with the
                    // handset microphone) is reported, not hidden.
                    routeDisplay.capture?.let { captureRoute ->
                        Text(
                            text = stringResource(
                                R.string.audio_route_microphone,
                                stringResource(audioRouteLabelRes(captureRoute.labelKey))
                            ),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(
                    onClick = {
                        eventsSink.press(InCallTags.AUDIO_DIALOG_CLOSE)
                        showAudioDialog = false
                    },
                    modifier = Modifier.testTag("incall_audio_route_close")
                ) {
                    Text(stringResource(R.string.close))
                }
            }
        )
    }
}

/** The ZRTP code nobody has compared yet, with Verify. */
@Composable
private fun ZrtpBanner(call: UnifiedCallInfo, onVerify: () -> Unit) {
    if (call.transportType == CallTransportType.SIP &&
        call.mediaEncryption == SipMediaEncryption.ZRTP &&
        call.zrtpSasToken.isNotBlank() &&
        !call.encryptionVerified &&
        call.phase == CallPhase.ACTIVE
    ) {
        Spacer(Modifier.height(10.dp))
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = Color(0xFFE37400).copy(alpha = 0.20f)
                .compositeOver(MaterialTheme.colorScheme.background),
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .testTag(InCallTags.ZRTP_BANNER)
                .clickable {
                    onVerify()
                }
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Rounded.LockOpen,
                    contentDescription = null,
                    tint = Color(0xFFE37400),
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.zrtp_sas_banner, call.zrtpSasToken),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = {
                        onVerify()
                    },
                    modifier = Modifier.testTag("incall_zrtp_banner_verify")
                ) {
                    Text(stringResource(R.string.zrtp_verify_action))
                }
            }
        }
    }
}

/** Request of the other side to turn the running call into a video call. */
@Composable
private fun VideoUpgradeBanner(call: UnifiedCallInfo, onRespondVideoUpgrade: (Boolean) -> Unit) {
    if (call.transportType == CallTransportType.SIP &&
        call.phase == CallPhase.ACTIVE &&
        call.incomingVideoOffer
    ) {
        Spacer(Modifier.height(10.dp))
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Rounded.Videocam,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.video_upgrade_request),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = {
                    onRespondVideoUpgrade(false)
                }, modifier = Modifier.testTag("incall_video_upgrade_decline")) {
                    Text(stringResource(R.string.decline))
                }
                TextButton(onClick = {
                    onRespondVideoUpgrade(true)
                }, modifier = Modifier.testTag("incall_video_upgrade_answer")) {
                    Text(stringResource(R.string.answer))
                }
            }
        }
    }
}

/** The other call of two, with Swap. */
@Composable
private fun SecondaryCallBanner(secondary: SecondaryCallInfo?, onSwap: () -> Unit) {
    val secondaryCall = secondary
    if (InCallLogic.showsSecondaryBanner(secondaryCall)) {
        val secondaryInfo = secondaryCall!!
        Spacer(Modifier.height(12.dp))
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .testTag(InCallTags.SECONDARY_BANNER)
                .clickable(enabled = canSwapWith(secondaryInfo)) {
                    onSwap()
                }
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    val secondaryInfoPeer = rememberPeer(secondaryInfo)
                    Text(
                        text = secondaryInfoPeer.titleOrUnknown(),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    SentNameLine(secondaryInfoPeer)
                    PersonalLabelLine(secondaryInfoPeer)
                    Text(
                        text = stringResource(
                            R.string.line_status_format,
                            stringResource(callPhaseLabelRes(secondaryInfo.phase.labelKey)),
                            secondaryInfo.lineLabel
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = {
                    onSwap()
                }, modifier = Modifier.testTag("incall_secondary_swap_button")) {
                    Icon(Icons.Rounded.SwapCalls, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.swap))
                }
            }
        }
    }
}

@Composable
private fun ConferenceParticipants(
    call: UnifiedCallInfo,
    secondary: SecondaryCallInfo?,
    onEndParticipant: (String) -> Unit
) {
    peerConferenceControls(call, secondary).forEach { control ->
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = control.label ?: stringResource(R.string.history_unknown),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(8.dp))
            TextButton(
                onClick = {
                    onEndParticipant(control.callId)
                },
                enabled = control.canEnd,
                modifier = Modifier.testTag("incall_conference_participant_end")
            ) {
                Text(stringResource(R.string.hangup))
            }
        }
    }
}

@Composable
private fun VideoFailureBanner(failure: VideoFailure?, detail: SipFailureText? = null) {
    val textRes = when (failure) {
        VideoFailure.CAMERA_NOT_WORKING -> R.string.in_call_camera_failed
        VideoFailure.VIDEO_DISPLAY_ERROR -> R.string.in_call_video_display_failed
        VideoFailure.UPGRADE_REJECTED -> R.string.sip_video_not_available
        VideoFailure.NO_HARDWARE_CODEC -> R.string.in_call_video_no_hardware
        VideoFailure.NO_SHARED_CODEC -> R.string.in_call_video_no_shared_codec
        null -> return
    }
    val baseText = stringResource(textRes)
    // #833 layout (Steve+Shri): the main line is exactly what the network
    // reported and the code is the small line under it; the app's own
    // wording is kept only when nothing was reported. #595 R4 privacy: the
    // detail carries no Server header value and no raw engine text.
    val detailText = InCallLogic.videoFailureBannerDetail(failure, detail)
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("in_call_video_failure_banner")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Rounded.VideocamOff,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = detailText?.main ?: baseText,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
                detailText?.code?.let { code ->
                    Text(
                        text = code,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f)
                    )
                }
            }
        }
    }
}

@Composable
private fun CallStatusTimerText(
    callId: String,
    phase: CallPhase,
    connectedAtMs: Long,
    connectedElapsedMs: Long,
    textColor: Color? = null,
    eventsSink: EvenStevenEventSinkSeam
) {
    var elapsedSec by remember(callId, connectedAtMs, connectedElapsedMs) { mutableLongStateOf(0L) }

    LaunchedEffect(phase, connectedAtMs, connectedElapsedMs) {
        if (connectedAtMs > 0L && (phase == CallPhase.ACTIVE || phase == CallPhase.ON_HOLD)) {
            while (true) {
                elapsedSec = InCallLogic.elapsedSeconds(
                    System.currentTimeMillis(),
                    connectedAtMs,
                    connectedElapsedMs,
                    SystemClock.elapsedRealtime()
                )
                delay(500L)
            }
        } else {
            elapsedSec = 0L
        }
    }

    val statusLine = when {
        phase == CallPhase.ACTIVE && connectedAtMs > 0L -> InCallLogic.formatDuration(elapsedSec)
        phase == CallPhase.ON_HOLD && connectedAtMs > 0L ->
            "${stringResource(R.string.phase_on_hold)} • ${InCallLogic.formatDuration(elapsedSec)}"
        else -> stringResource(callPhaseLabelRes(phase.labelKey))
    }
    // Issue #489: emit the PHASE LABEL only, on distinct change - never the
    // 500 ms timer digits. Keyed by call so a new call re-announces its phase.
    val phaseLabel = stringResource(callPhaseLabelRes(phase.labelKey))
    LaunchedEffect(callId, phaseLabel) {
        eventsSink.text(kind = "status_line", text = phaseLabel, screen = InCallEventSites.SCREEN)
    }
    Text(
        text = statusLine,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Medium,
        // Over video the caller forces white; otherwise hold stays an error
        // color and the live timer uses the theme primary.
        color = textColor ?: if (phase == CallPhase.ON_HOLD) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.primary
        }
    )
}

/**
 * Contrast scrim for the caller identity while the full-screen video stage is
 * shown: a rounded translucent black panel so white text stays readable over
 * any video frame. Audio calls render the content untouched, keeping the
 * theme's onSurface colors and the original layout.
 */
@Composable
private fun IdentityScrim(onVideo: Boolean, content: @Composable () -> Unit) {
    if (!onVideo) {
        content()
        return
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Color.Black.copy(alpha = VIDEO_HEADER_SCRIM_ALPHA))
            .padding(horizontal = 16.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

/**
 * One of [parts] equal flexible gaps of the call screen. Reports their total, the
 * height nothing uses (#833); 0 while the call rings or when the gap is gone.
 */
@Composable
private fun ColumnScope.SpareHeightSpacer(phase: CallPhase, parts: Int, onSpareHeight: (Int) -> Unit) {
    val report by rememberUpdatedState(onSpareHeight)
    key(phase == CallPhase.INCOMING) {
        Spacer(
            Modifier
                .weight(1f)
                .onSizeChanged { if (phase != CallPhase.INCOMING) report(it.height * parts) }
        )
        DisposableEffect(Unit) { onDispose { report(0) } }
    }
}

/**
 * The call info and, as an optional second child, the transcript below it. The
 * transcript gets all of [height] the info leaves, but at least
 * [minSecond]; if that is more than there is, the caller's scroll reaches the rest. The slow-phone question uses the same place.
 */
@Composable
private fun InfoWithTranscript(height: Dp, minSecond: Dp, modifier: Modifier, content: @Composable () -> Unit) {
    Layout(content, modifier) { measurables, constraints ->
        val info = measurables[0].measure(constraints.copy(minHeight = 0))
        val transcript = measurables.getOrNull(1)?.measure(
            Constraints.fixed(
                constraints.maxWidth,
                maxOf(height.roundToPx() - info.height, minSecond.roundToPx())
            )
        )
        layout(constraints.maxWidth, info.height + (transcript?.height ?: 0)) {
            info.place(0, 0)
            transcript?.place(0, info.height)
        }
    }
}

/**
 * Holds the transcript. Height beyond [TRANSCRIPT_GOOD_HEIGHT] is spare (#833):
 * the failure banner may take that much from the text.
 */
@Composable
private fun TranscriptSlot(onSpareHeight: (Int) -> Unit, content: @Composable () -> Unit) {
    val report by rememberUpdatedState(onSpareHeight)
    val goodHeight = with(LocalDensity.current) { TRANSCRIPT_GOOD_HEIGHT.roundToPx() }
    Box(Modifier.onSizeChanged { report((it.height - goodHeight).coerceAtLeast(0)) }) {
        content()
        DisposableEffect(Unit) { onDispose { report(0) } }
    }
}

private val TRANSCRIPT_MIN_HEIGHT = 160.dp
private val TRANSCRIPT_GOOD_HEIGHT = 120.dp

@Composable
private fun InCallDtmfKeypad(onDigit: (Char) -> Unit) {
    val rows = InCallLogic.DTMF_ROWS
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            rows.forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    row.forEach { ch ->
                        // #489 catalog DTMF ids: incall_dtmf_key_<digit|star|hash>
                        val dtmfTag = when (ch) {
                            '*' -> "incall_dtmf_key_star"
                            '#' -> "incall_dtmf_key_hash"
                            else -> "incall_dtmf_key_$ch"
                        }
                        Surface(
                            shape = RoundedCornerShape(24.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .clip(RoundedCornerShape(24.dp))
                                .clickable { onDigit(ch) }
                                // #8: digit merges into the clickable node —
                                // one TalkBack stop per DTMF key.
                                .semantics(mergeDescendants = true) {}
                                .testTag(dtmfTag)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = ch.toString(),
                                    style = MaterialTheme.typography.headlineSmall,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CallStatRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 12.dp)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = FontFamily.Monospace,
                textDirection = TextDirection.Ltr
            ),
            textAlign = TextAlign.End,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
    }
}

internal fun audioRouteIcon(route: AudioRoute): ImageVector = when (route) {
    AudioRoute.EARPIECE -> Icons.Rounded.PhoneInTalk
    AudioRoute.SPEAKER -> Icons.AutoMirrored.Rounded.VolumeUp
    AudioRoute.BLUETOOTH -> Icons.Rounded.BluetoothAudio
    AudioRoute.WIRED_HEADSET -> Icons.Rounded.HeadsetMic
}

/**
 * Icon-only caller-source badge (issue #37): person for a saved contact, the
 * SIM/signal mark for a caller-supplied network name, dialpad for a number.
 * No visible text label; the call site carries a localized contentDescription
 * so TalkBack announces the provenance distinction.
 */
private fun callerSourceBadgeIcon(badge: CallerSourceBadge): ImageVector = when (badge) {
    CallerSourceBadge.CONTACT -> Icons.Rounded.Person
    CallerSourceBadge.NETWORK -> Icons.Rounded.SimCard
    CallerSourceBadge.NUMBER -> Icons.Rounded.Dialpad
}
