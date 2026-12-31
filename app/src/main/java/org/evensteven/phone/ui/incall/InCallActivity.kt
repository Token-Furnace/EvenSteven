package org.evensteven.phone.ui.incall

import android.Manifest
import android.app.KeyguardManager
import android.net.Uri
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import org.evensteven.phone.ui.withRefusedVideo
import org.evensteven.phone.service.IncomingCallUiVisibility
import org.evensteven.phone.ui.rememberPermissionOrAppInfo
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.zIndex
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import org.evensteven.phone.R
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.appseam.AppSeamEvenStevenEventSink
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.openSpamPageIfCurrent
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.ui.seam.EvenStevenEventSinkSeam
import org.evensteven.phone.service.CallActionReceiver
import org.evensteven.phone.service.SipCallTransitions
import org.evensteven.phone.service.notificationTarget
import org.evensteven.phone.labcontrol.RegisterLabHost
import org.evensteven.phone.ui.components.callFailureLine
import org.evensteven.phone.ui.theme.EvenStevenTheme

/**
 * Unified Google Pixel Phone (Material You) In-Call UI for both GSM/CDMA and SIP calls.
 * Manages lock-screen wake and smart proximity-sensor screen blanking.
 *
 * This activity owns only Android lifecycle, intent handling, permission
 * requests, coordinator binding, and the proximity wake lock. Rendering
 * lives in [PixelInCallScreen] (InCallScreen.kt) and pure decisions live in
 * [InCallLogic] / [DtmfBuffer] (InCallLogic.kt).
 */
class InCallActivity : ComponentActivity() {

    private val eventsSink: EvenStevenEventSinkSeam = AppSeamEvenStevenEventSink

    private var proximityWakeLock: PowerManager.WakeLock? = null
    // #1221: set by the call screen; onResume bumps it so the mic notice re-reads RECORD_AUDIO.
    private var micRecheckBump: (() -> Unit)? = null
    // #1221 reopen: host-side outcome of the mid-call-grant capture reopen for
    // the notice gate (null = no grant handled yet; PENDING keeps the notice
    // until the outcome is known). Read by the root decision on every recheck
    // tick, which recomposes with the fresh value.
    private var micReopenOutcome: MicReopenOutcome? = null
    // #1249 F1: the outcome belongs to the call whose grant produced it (stored
    // next to it); a refused outcome from another call must never gate this one.
    private var micReopenOutcomeCallId: String? = null
    // #1249mic words: exact refusal reason behind a refused reopen (the card's
    // small line shows it exactly, e.g. SDK_ERROR); null = invoked or dead-flow.
    // #1221 reopen: last observed RECORD_AUDIO verdict for grant-transition
    // detection (false->true only); initialized at onCreate so a call answered
    // with the permission already in place never re-opens on resume.
    private var micGrantedPrev: Boolean = false
    // #1249 F2: verdict snapshot at the last app-leaving pause, so a boundary
    // recheck on return can see a revoke+regrant that happened while away
    // (verdict equal on both sides cannot prove continuity by itself).
    private var micGrantedPauseSnapshot: Boolean? = null
    // #1249mic P2: a dialog grant consumed by the permission result before
    // onResume must survive the resume boundary recheck (same grant, one engine
    // reopen); cleared when the loss is observed again or after the resume pass.
    private var micGrantConsumedByResult = false
    // #1249mic P2 edge: set only when the seam actually invoked the engine reopen
    // (an ineligible call at grant time must not mark consumption).
    private var micGrantReopenConsumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        micGrantedPrev =
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        // #834 D3: even if the task ever joins another one again, the Recents
        // overview must never render this screen (#846 card would leak call UI
        // and captions). FLAG_SECURE blanks every snapshot/thumbnail path the
        // screenshot switch does not cover (measured: the live card of the
        // foreground task still rendered without it).
        // Debug builds must allow screenshots, recording and casting of every
        // screen (Steve, 2026-12-23): skip both capture blocks when DEBUG;
        // release builds keep them unchanged.
        if (!org.evensteven.phone.BuildConfig.DEBUG) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            if (android.os.Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        }
        enableEdgeToEdge()
        configureLockScreenFlags()
        if (savedInstanceState == null) handleActionIntent(intent)

        setContent {
            val app = EvenStevenApp.instance
            val settings by app.settingsRepository.settings.collectAsState()
            val callState by app.callCoordinator.callState.collectAsState()
            val sipRecordingActive by app.callCoordinator.sipRecordingActive.collectAsState()
            // #834: coordinator-owned live captions (process-scoped, so it
            // survives lock/background/rotation); filtered to the primary call.
            val liveCaptions by app.callCoordinator.liveCaptions.collectAsState()
            val captionPlans by app.callCoordinator.captionPlans.collectAsState()
            val noCaptionsReasons by app.callCoordinator.noCaptionsReasons.collectAsState()
            // #56: actual Android audio route sampled while a SIP call exists;
            // null sides keep the engine-confirmed values.
            val actualAudioRoutes by app.callCoordinator.actualAudioRoutes.collectAsState()
            val callNotice by app.callCoordinator.lastCallError.collectAsState()
            val callFailure by app.callCoordinator.lastCallFailure.collectAsState()
            val btHeadsetNotice by app.callCoordinator.bluetoothHeadsetNotice.collectAsState()
            val btHeadsetStatus by app.callCoordinator.bluetoothHeadsetStatus.collectAsState()
            val hostContext = androidx.compose.ui.platform.LocalContext.current
            val recordAudioGrantedNow =
                ContextCompat.checkSelfPermission(hostContext, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
            val recordingEnabled = app.callCoordinator.recordingTileNow(recordAudioGrantedNow)
            // Issue #60: permission loss stops (and discards) any active
            // recording promptly instead of leaving it running unpermitted.
            LaunchedEffect(recordAudioGrantedNow, sipRecordingActive) {
                app.callCoordinator.reconcileRecordingPermission(recordAudioGrantedNow)
            }
            // #1221 reopen: permission loss observed again forgets the per-call
            // reopen cache and outcome, so a revoke->grant cycle re-opens once
            // more instead of replaying the cached refusal.
            LaunchedEffect(recordAudioGrantedNow) {
                if (!recordAudioGrantedNow) {
                    val live = app.callCoordinator.callState.value.primaryCall
                    live?.callId?.let { app.callCoordinator.micReopenReset(it) }
                    this@InCallActivity.micReopenOutcome = null
                    this@InCallActivity.micReopenOutcomeCallId = null
                    this@InCallActivity.micGrantedPrev = false
                    // #1249mic P2: observed loss is a distinct grant cycle - the
                    // consumed-dialog-grant guard must not suppress its reopen.
                    this@InCallActivity.micGrantConsumedByResult = false
                }
            }
            // #1221: the mic-missing notice re-reads RECORD_AUDIO on every
            // permission result and on resume; the tick makes those rechecks
            // recompose the screen (granted mid-call clears the notice).
            val micRecheckTick = remember { mutableStateOf(0) }
            micRecheckBump = { micRecheckTick.value++ }
            val micAllow = rememberPermissionOrAppInfo(onResult = {
                micRecheckTick.value++
                // #1221: granted mid-call while on screen: the existing seam
                // re-asserts the microphone foreground-service type
                // ("RECORD_AUDIO granted only now"). No live-upgrade claim:
                // whether the connected engine capture re-opens is not proven
                // here; wording promises the permission, never live mic.
                org.evensteven.phone.service.SipForegroundService.onAppVisible(this@InCallActivity)
                // #1221 reopen: if this result granted RECORD_AUDIO while a SIP
                // call is live, re-initialize capture on the RUNNING call before
                // the notice may clear (Option A) or keep the honest persisted
                // state (Option B on refusal).
                val grantWasDeniedBefore = !micGrantedPrev
                micGrantReopenSeam()
                // #1249mic P2: remember a dialog grant this result actually
                // consumed (marker flipped false->true AND the engine reopen was
                // invoked) so the resume boundary recheck cannot erase it as a
                // boundary flip of the same grant (ActivityResult can arrive
                // before onResume). An ineligible call at grant time never marks
                // consumption: the resume seam must still reopen once the call
                // is live.
                if (grantWasDeniedBefore && micGrantedPrev && micGrantReopenConsumed) {
                    micGrantConsumedByResult = true
                }
                micGrantReopenConsumed = false
            })
            // #1221: read at ROOT scope. The screen content lambda is
            // non-restartable; a tick read inside it subscribes only the
            // NoticesAboveCall scope and re-uses the lambda's stale captured
            // permission verdict. Reading here invalidates the root scope, so
            // a bump re-executes the root checkSelfPermission read fresh.
            val micRecheckArmed = micRecheckTick.value >= 0
            // #1249mic: the reopen sound-count watch state, read at ROOT scope
            // the same way: a resolution (PROVEN/DEAD) re-executes the root read
            // fresh so the notice decisions below never see a stale flow.
            val micReopenFlowState by app.callCoordinator.micReopenFlow.collectAsState()
            var showRecordingConsent by remember { mutableStateOf(false) }
            // #489 W2: base seen host (PixelInCallScreen registers the
            // dialog-rich top host while a call is shown).
            RegisterLabHost(
                activityName = "org.evensteven.phone.ui.incall.InCallActivity",
                activeTab = { null },
                openDialogs = {
                    if (showRecordingConsent) {
                        listOf("incall_recording_consent")
                    } else {
                        emptyList()
                    }
                },
            )
            var showKeypad by rememberSaveable { mutableStateOf(false) }

            val primary = callState.primaryCall
            val currentPrimary by rememberUpdatedState(primary)
            // #827: the SIM call waiting beside a live SIP primary; its
            // Answer/Reject must target the live secondary, re-read at tap time.
            val currentSecondary by rememberUpdatedState(callState.secondaryCall)
            // Keyed by call id: replacing the primary call clears the buffer,
            // while activity recreation restores it via rememberSaveable.
            var dtmfText by rememberSaveable(primary?.callId) { mutableStateOf("") }

            // #49 follow-up: a lambda is not saveable, so rememberSaveable keeps
            // the call-bound request (id + transport + action discriminator) and
            // the action is rebuilt on restore. Rotation is pinned no-recreate,
            // but any other config change (or a system destroy/restore) while
            // the CAMERA prompt is up recreates the activity; plain remember{}
            // dropped the deferred action silently.
            var pendingVideoAction by rememberSaveable(
                stateSaver = Saver(
                    save = { it?.encode() },
                    restore = { PendingVideoRequest.decode(it) }
                )
            ) { mutableStateOf<PendingVideoRequest?>(null) }

            fun runPendingVideoAction(request: PendingVideoRequest) {
                when (request.action) {
                    PendingVideoAction.ANSWER_WITH_VIDEO ->
                        app.callCoordinator.answerCurrentOrById(
                            request.callId,
                            request.transport,
                            withVideo = true
                        )
                    PendingVideoAction.TOGGLE_VIDEO -> app.callCoordinator.toggleSipVideo()
                    PendingVideoAction.ACCEPT_REMOTE_UPGRADE ->
                        app.callCoordinator.respondToRemoteVideoUpgrade(true)
                }
            }

            val cameraPermissionLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestPermission()
            ) { granted ->
                val pending = pendingVideoAction
                pendingVideoAction = null
                if (granted && pending != null) {
                    val current = currentPrimary
                    if (current != null && pending.canRunFor(current.callId, current.transportType)) {
                        runPendingVideoAction(pending)
                    }
                } else if (!granted && pending != null) {
                    // Media item (b): a denied camera permission used to drop
                    // the video action silently.
                    // Also reached with no prompt when the denial is permanent.
                    // "Answer with video" must not leave the call ringing.
                    val current = currentPrimary
                    when {
                        current != null &&
                            pending.answersWithAudioOnDenial(current.callId, current.transportType) ->
                            app.callCoordinator.answerCurrentOrById(
                                pending.callId,
                                pending.transport,
                                withVideo = false
                            )
                        // Issue #750 Part B follow-up (G2): CAMERA refused while
                        // accepting the remote video upgrade request - the
                        // request is never answered by the granted branch, so
                        // the refusal goes out here instead of leaving the
                        // remote re-INVITE ringing unanswered behind a cleared
                        // banner. The stale-call guard keeps it on this call.
                        current != null &&
                            pending.refusesRemoteUpgradeOnDenial(current.callId, current.transportType) ->
                            app.callCoordinator.respondToRemoteVideoUpgrade(false)
                    }
                    Toast.makeText(
                        this@InCallActivity,
                        R.string.in_call_camera_permission_denied,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }

            fun runWithCameraPermission(call: UnifiedCallInfo, action: PendingVideoAction) {
                if (ContextCompat.checkSelfPermission(this@InCallActivity, Manifest.permission.CAMERA)
                    == PackageManager.PERMISSION_GRANTED
                ) {
                    val current = currentPrimary
                    if (current != null && InCallLogic.isCurrentCall(
                            call.callId,
                            call.transportType,
                            current.callId,
                            current.transportType
                        )
                    ) {
                        runPendingVideoAction(
                            PendingVideoRequest(call.callId, call.transportType, action)
                        )
                    }
                } else {
                    // A quick second tap: Android refuses a second prompt at once, which
                    // would look like a denial before the user has chosen.
                    if (pendingVideoAction?.canRunFor(call.callId, call.transportType) == true) return
                    pendingVideoAction = PendingVideoRequest(call.callId, call.transportType, action)
                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                }
            }

            LaunchedEffect(primary) {
                // #840: a null primaryCall alone never means the call is over -
                // the outgoing dial/connect path can compose an empty state over
                // a leg that is still engine-live (quiet-leg displacement, engine
                // shutdown reentrancy, connect-slot races). Finishing here would
                // kill the in-call UI for the whole call (nothing relaunches it
                // on connect) and orphan the leg until an outside hangup. Only
                // finish when no live leg or pending dial remains anywhere; a
                // transient null over live legs waits for them to clear (or the
                // primary to come back) instead of tearing the surface down.
                if (primary == null && !app.callCoordinator.hasLiveCallLegs()) {
                    finishInCallUi()
                    finish()
                } else if (primary == null) {
                    while (isActive) {
                        delay(100L)
                        if (app.callCoordinator.hasLiveCallLegs()) continue
                        if (callState.primaryCall == null) {
                            finishInCallUi()
                            finish()
                        }
                        break
                    }
                }
            }
            // #1249 F1: the reopen outcome belongs to one call; when the primary
            // call ID changes the stored outcome (refused during the previous
            // call) must not gate the new one.
            LaunchedEffect(primary?.callId) {
                if (micReopenOutcomeCallId != null && primary?.callId != micReopenOutcomeCallId) {
                    val previous = micReopenOutcomeCallId
                    micReopenOutcome = null
                    micReopenOutcomeCallId = null
                    // #1249mic3 new-call reset: the previous call's reopen watch,
                    // cached refusal and flow state must not card or suppress the
                    // new call (stale DEAD/UNRESOLVED flow included).
                    EvenStevenApp.instance.callCoordinator.micReopenReset(previous!!)
                }
            }

            CallOrientationEffect(this@InCallActivity, InCallLogic.showVideoStage(primary))

            // Smart proximity sensor lock: active only when on earpiece during live/dialing audio call and keypad closed
            LaunchedEffect(primary?.phase, primary?.audioRoute, primary?.isVideoCall, showKeypad) {
                val shouldLockProximity = primary != null &&
                    InCallLogic.shouldLockProximity(
                        phase = primary.phase,
                        audioRoute = primary.audioRoute,
                        isVideoCall = primary.isVideoCall,
                        showKeypad = showKeypad
                    )
                if (shouldLockProximity) acquireProximityLock() else releaseProximityLock()
            }

            // Issue #29/#30: a keypad left open across a phase exit (hold,
            // swap, disconnecting) would show dead keys; close it as soon
            // as the current call can no longer send DTMF.
            LaunchedEffect(primary?.phase) {
                if (primary != null && !InCallLogic.canSendDtmf(primary.phase)) {
                    showKeypad = false
                }
            }

            EvenStevenTheme(
                themeMode = settings.themeMode,
                dynamicColor = settings.dynamicColor
            ) {
                val callProblems by app.callCoordinator.callProblems.collectAsState()
                var spareHeightPx by remember { mutableStateOf(0) }
                var bannerUp by remember { mutableStateOf(false) }
                val room = with(androidx.compose.ui.platform.LocalDensity.current) {
                    InCallLogic.hasRoomForFailureBanner(
                        spareDp = spareHeightPx.toDp().value,
                        // InCallNoticeBanner: two text lines or the Close button, and its paddings.
                        bannerDp = maxOf(
                            48f, 2 * MaterialTheme.typography.bodyMedium.lineHeight.toDp().value
                        ) + 28f,
                        bannerUp = bannerUp,
                        showKeypad = showKeypad,
                        otherNotice = callNotice != null
                    )
                }
                val failureBanner = callFailure?.takeIf { room && InCallLogic.showsFailureBanner(it, callState) }
                androidx.compose.runtime.DisposableEffect(failureBanner) {
                    IncomingCallUiVisibility.failureBanner.value = failureBanner
                    onDispose { IncomingCallUiVisibility.failureBanner.value = null }
                }
                androidx.compose.runtime.SideEffect { bannerUp = failureBanner != null }
                NoticesAboveCall(ownSpace = failureBanner != null, screen = {
                if (primary != null) {
                    // #750 Part B (planner): the in-call buttons read the
                    // INVITE-pinned verdicts first (no second pin of our own);
                    // a pinned audio-only provider also hides video offers, and
                    // a null pin (legacy / outgoing) keeps the live domain read.
                    val pinnedCanVideo = InCallLogic.videoOfferAllowed(
                        primary,
                        accountVideoLive = {
                            val id = (primary.lineId as? CallLineId.Sip)?.accountId
                            id?.let(app.sipAccountRepository::getAccount)?.videoEnabled ?: true
                        },
                        audioOnlyDomain = {
                            val id = (primary.lineId as? CallLineId.Sip)?.accountId
                            val account = id?.let(app.sipAccountRepository::getAccount)
                            account?.domain?.let(SipCallTransitions::isAudioOnlyProviderDomain) == true
                        }
                    )
                    val videoTileAllowed = primary.localVideoEnabled || pinnedCanVideo
                    PixelInCallScreen(
                        call = primary,
                        onOpenSpamPage = { page -> openSpamPage(primary, page) },
                        videoTileAllowed = videoTileAllowed,
                        answerVideoAllowed = pinnedCanVideo,
                        upgradeAcceptAllowed = pinnedCanVideo,
                        secondary = callState.secondaryCall,
                        isOled = settings.themeMode == ThemeMode.OLED_BLACK,
                        showKeypad = showKeypad,
                        onToggleKeypad = {
                            // Issue #29/#30: open only while DTMF can be sent.
                            if (InCallLogic.canSendDtmf(primary.phase)) showKeypad = !showKeypad
                        },
                        onAnswer = {
                            val current = currentPrimary
                            if (current != null && InCallLogic.isCurrentCall(
                                    primary.callId, primary.transportType,
                                    current.callId, current.transportType
                                )
                            ) {
                                app.callCoordinator.answerCurrentOrById(
                                    current.callId,
                                    current.transportType,
                                    withVideo = false
                                )
                            }
                        },
                        onAnswerVideo = {
                            runWithCameraPermission(primary, PendingVideoAction.ANSWER_WITH_VIDEO)
                        },
                        onDecline = {
                            val current = currentPrimary
                            if (current != null && InCallLogic.isCurrentCall(
                                    primary.callId, primary.transportType,
                                    current.callId, current.transportType
                                )
                            ) {
                                app.callCoordinator.declineCurrentOrById(current.callId, current.transportType)
                            }
                        },
                        onHangup = {
                            val current = currentPrimary
                            if (current != null && InCallLogic.isCurrentCall(
                                    primary.callId, primary.transportType,
                                    current.callId, current.transportType
                                )
                            ) {
                                app.callCoordinator.hangupCurrentOrById(current.callId, current.transportType)
                            }
                        },
                        // Issue #29/#30: mute/hold are callId-scoped like
                        // answer/decline — a primary swap between render and
                        // tap must never retarget them onto the new call.
                        onToggleMute = {
                            val current = currentPrimary
                            if (current != null && InCallLogic.isCurrentCall(
                                    primary.callId, primary.transportType,
                                    current.callId, current.transportType
                                )
                            ) {
                                app.callCoordinator.toggleMute()
                            }
                        },
                        onToggleHold = {
                            val current = currentPrimary
                            if (current != null && InCallLogic.isCurrentCall(
                                    primary.callId, primary.transportType,
                                    current.callId, current.transportType
                                )
                            ) {
                                app.callCoordinator.toggleHold()
                            }
                        },
                        onToggleVideo = {
                            if (primary.localVideoEnabled) {
                                if (currentPrimary != null) app.callCoordinator.toggleSipVideo()
                            } else {
                                runWithCameraPermission(primary, PendingVideoAction.TOGGLE_VIDEO)
                            }
                        },
                        onToggleSelfView = {
                            app.callCoordinator.toggleSelfView()
                        },
                        onRespondVideoUpgrade = { accept ->
                            if (accept) {
                                runWithCameraPermission(primary, PendingVideoAction.ACCEPT_REMOTE_UPGRADE)
                            } else if (currentPrimary != null) {
                                app.callCoordinator.respondToRemoteVideoUpgrade(false)
                            }
                        },
                        onSwitchCamera = {
                            // #529: switchSipCamera() is a callId-less engine op on
                            // _sipActiveCall. It must fire only while the rendered call
                            // IS the SIP call: a cellular-primary swap (or a null
                            // primary) must not flip a camera on a leg the user is not
                            // looking at. Same decision class as the video toggle's
                            // disable branch, with the rendered call's transport made
                            // explicit; called side, only a SIP call, still reaches it.
                            val current = currentPrimary
                            if (current != null && current.transportType == CallTransportType.SIP) {
                                app.callCoordinator.switchSipCamera()
                            }
                        },
                        onBindVideoWindows = { remote, preview ->
                            app.callCoordinator.setSipVideoWindows(remote, preview)
                        },
                        onVerifyZrtp = { verified ->
                            if (currentPrimary != null) app.callCoordinator.verifyZrtpSas(verified)
                        },
                        callProblems = callProblems,
                        onLoadCallQuality = app.callCoordinator::callQuality,
                        onLoadSipCallStats = { callId ->
                            val current = currentPrimary
                            if (current != null && InCallLogic.isCurrentCall(
                                    callId, null, current.callId, current.transportType
                                )
                            ) {
                                app.callCoordinator.getSipCallStats(callId)
                            } else {
                                null
                            }
                        },
                        // #827: the waiting-card actions act on the secondary
                        // SIM call by id+transport, never on the SIP primary.
                        // Answer holds SIP first (coordinator dispatch); decline
                        // leaves the SIP call untouched.
                        onAnswerWaiting = {
                            val waiting = currentSecondary
                            if (waiting != null &&
                                waiting.transportType == CallTransportType.CELLULAR
                            ) {
                                app.callCoordinator.answerCurrentOrById(
                                    waiting.callId,
                                    waiting.transportType
                                )
                            }
                        },
                        onDeclineWaiting = {
                            val waiting = currentSecondary
                            if (waiting != null &&
                                waiting.transportType == CallTransportType.CELLULAR
                            ) {
                                app.callCoordinator.declineCurrentOrById(
                                    waiting.callId,
                                    waiting.transportType
                                )
                            }
                        },
                        onSwap = {
                            val current = currentPrimary
                            if (current != null && InCallLogic.isCurrentCall(
                                    primary.callId, primary.transportType,
                                    current.callId, current.transportType
                                )
                            ) {
                                app.callCoordinator.swapCalls()
                            }
                        },
                        onMerge = {
                            val current = currentPrimary
                            if (current != null && InCallLogic.isCurrentCall(
                                    primary.callId, primary.transportType,
                                    current.callId, current.transportType
                                )
                            ) {
                                app.callCoordinator.mergeConference()
                            }
                        },
                        onEndParticipant = { legId -> app.callCoordinator.endConferenceParticipant(legId) },
                        onSpareHeight = { spareHeightPx = it },
                        recordingEnabled = recordingEnabled,
                        recordingActive = sipRecordingActive,
                        onToggleRecording = {
                            if (sipRecordingActive) {
                                app.callCoordinator.stopSipRecording()
                            } else {
                                // Issue #60: explicit consent FLOW — a dialog the
                                // user can decline — before any recording starts.
                                // Declining only dismisses; nothing is captured.
                                showRecordingConsent = true
                            }
                        },
                        onSelectAudioRoute = { route ->
                            val current = currentPrimary
                            if (current != null && InCallLogic.isCurrentCall(
                                    primary.callId, primary.transportType,
                                    current.callId, current.transportType
                                )
                            ) {
                                app.callCoordinator.selectAudioRoute(route)
                            }
                        },
                        // #56: actual Android device state, when sampled,
                        // overrides the engine-confirmed route per side. The
                        // sampler only runs for SIP calls, so a cellular
                        // primary never inherits a SIP audio observation.
                        actualPlayback = actualAudioRoutes.playback
                            .takeIf { primary.transportType == CallTransportType.SIP },
                        actualCapture = actualAudioRoutes.capture
                            .takeIf { primary.transportType == CallTransportType.SIP },
                        // #56 slice 6: the coordinator observation stamp for
                        // the settle-window age; irrelevant while the actual
                        // sides are null.
                        actualRoutesObservedAtElapsedMs =
                            app.callCoordinator.actualRoutesObservedAtElapsedMsStamp,
                        // #831 D2: engine report / request dispatch stamps and
                        // the UNAVAILABLE flag of the newest accepted report,
                        // read like the observation stamp above.
                        confirmedAtMs = app.callCoordinator.audioRouteReportedAtElapsedMsStamp,
                        requestedAtMs = app.callCoordinator.audioRouteRequestedAtElapsedMsStamp,
                        engineReportUnavailable = app.callCoordinator.lastEngineReportUnavailable,
                        dtmfTyped = dtmfText,
                        onDtmfDigit = { ch ->
                            val current = currentPrimary
                            // Issue #29/#30: digits count only on the rendered
                            // call while it can send DTMF (ACTIVE); otherwise
                            // neither the buffer nor the tone moves.
                            if (current != null && InCallLogic.canSendDtmf(current.phase) &&
                                InCallLogic.isCurrentCall(
                                    primary.callId, primary.transportType,
                                    current.callId, current.transportType
                                )
                            ) {
                                // Issue #749: append only after the send is
                                // accepted — a refused/failed digit must never
                                // appear entered (the coordinator result is the
                                // transmission gate; refusal cases are logged
                                // there / in the engine, digit-free).
                                if (app.callCoordinator.sendDtmf(ch)) {
                                    val buffer = DtmfBuffer(current.callId, dtmfText).append(ch)
                                    if (buffer.text != dtmfText) {
                                        dtmfText = buffer.text
                                    }
                                }
                            }
                        },
                        // #833: the question fills the room a failure banner needs, so it
                        // waits until the user has closed the failure.
                        captionPlan = captionPlans[primary.callId]?.takeIf { settings.captionsEnabled }?.let {
                            if (InCallLogic.showsFailureBanner(callFailure, callState)) it.copy(ask = false) else it
                        },
                        onSlowPhoneCaptions = { app.settingsRepository.setSlowPhoneCaptions(it) },
                        // #1221: notice whenever the primary SIP call is
                        // answered/active without RECORD_AUDIO, regardless of
                        // direction; micShown re-reads the live permission on
                        // every recheck tick (grant mid-call clears it).
                        showMicNotice = MicNoticeDecisions.showsMicNotice(
                                primary, recordAudioGrantedNow, micReopenOutcomeFor(primary), micReopenFlowState
                            ) && micRecheckArmed,
                        showMicAllowedDead = MicNoticeDecisions.showsAllowedDeadNotice(
                            primary,
                            recordAudioGrantedNow,
                            micReopenOutcomeFor(primary),
                            micReopenFlowState,
                            refusal = primary?.callId?.let { app.callCoordinator.micReopenRefusalForCall(it) },
                            soundAdvancing = primary?.callId?.let { app.callCoordinator.micCaptureAdvancing(it) } ?: false
                        ),
                        micDeadReasonLine = primary?.callId?.let { callId ->
                            app.callCoordinator.micReopenRefusalForCall(callId)?.name ?: ""
                        } ?: "",
                        micDeadMoreReason = primary?.callId?.let { callId ->
                            app.callCoordinator.micReopenRefusalForCall(callId)?.name
                                ?: getString(R.string.mic_allowed_dead_reason_nosound)
                        } ?: getString(R.string.mic_allowed_dead_reason_nosound),
                        onAllowMic = {
                            // #1221 Allow button: the #981 permission-or-app-info
                            // seam requests RECORD_AUDIO; a denial Android will not
                            // re-ask (no rationale before/after) opens App info
                            // itself, rationale-present denials stay in-app for
                            // another ask. Tap-time shouldShowRationale cannot
                            // tell first-ask from permanent deny, so the request
                            // always runs first and the result decides — the same
                            // flow PermissionOrAppInfo already proves.
                            micAllow(arrayOf(Manifest.permission.RECORD_AUDIO))
                        },
                        btHeadsetNotice = btHeadsetNotice,
                        btHeadsetStatus = btHeadsetStatus,
                        tryHeadsetAllowed = app.callCoordinator.bluetoothHeadsetTryAllowed(),
                        onTryHeadset = {
                            val current = currentPrimary
                            if (current != null &&
                                primary.transportType == CallTransportType.SIP &&
                                InCallLogic.isCurrentCall(
                                    primary.callId, primary.transportType,
                                    current.callId, current.transportType
                                )
                            ) {
                                app.callCoordinator.tryBluetoothHeadset()
                            }
                        },
                        // Not when captions are off, for all calls or by the slow-phone choice.
                        noCaptions = noCaptionsReasons[primary.callId]?.takeIf {
                            settings.captionsEnabled && captionPlans[primary.callId]?.far != false
                        },
                        presentationAllowsName = primary.callerNameAllowsName,
                        captions = liveCaptions?.takeIf { it.callKey == primary.callId },
                        eventsSink = eventsSink
                    )
                }

            }, notices = {
            // #532 follow-up + #750: in-call notices surface non-modally as an
            // inline banner instead of a dialog; dismiss still consumes the
            // shared coordinator flow once so no surface re-shows it.
            // #833: a failed call is a banner here too, never the dialog, which
            // would cover Answer/Decline or the controls of the call on screen.
            // While a call rings, or without room for it beside the controls, the
            // failure waits in its slot; if it is not closed here, the main screen opens the full dialog after the call.
                callNotice?.let { err ->
                    InCallNoticeBanner(
                        message = err.message,
                        onDismiss = { app.callCoordinator.consumeCallError() }
                    )
                }
                failureBanner?.let { chain ->
                    InCallNoticeBanner(
                        message = callFailureLine(
                            org.evensteven.phone.ui.chainToFailureVerdict(
                                chain,
                                org.evensteven.phone.ui.callFailureWords(this@InCallActivity),
                                org.evensteven.phone.ui.callFailureAppEndedRingingLine(this@InCallActivity)
                            )
                                .withRefusedVideo(this@InCallActivity, chain, app.callCoordinator.placedWithVideo(chain), short = true)
                        ),
                        onDismiss = { app.callCoordinator.consumeLastCallFailure() },
                        kind = "failure"
                    )
                }
            })
            }

            // Issue #60 consent flow: explicit per-call agreement, declinable.
            // Confirming rechecks RECORD_AUDIO at tap time (never cached)
            // and still requires the persisted opt-in in the coordinator.
            if (showRecordingConsent) {
                val consentTitle = stringResource(R.string.recording_consent_title)
                val consentBody = stringResource(R.string.recording_consent_body)
                LaunchedEffect(showRecordingConsent, consentTitle) {
                    eventsSink.text(
                        kind = "dialog",
                        text = "$consentTitle: $consentBody",
                        screen = InCallEventSites.SCREEN
                    )
                }
                AlertDialog(
                    onDismissRequest = { showRecordingConsent = false },
                    title = { Text(consentTitle) },
                    text = { Text(consentBody) },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                eventsSink.press(InCallTags.RECORDING_CONSENT_START)
                                showRecordingConsent = false
                                val grantedNow = ContextCompat.checkSelfPermission(
                                    hostContext, Manifest.permission.RECORD_AUDIO
                                ) == PackageManager.PERMISSION_GRANTED
                                app.callCoordinator.toggleSipRecording(
                                    explicitTapConsent = true,
                                    recordAudioGranted = grantedNow
                                )
                            },
                            modifier = Modifier.testTag(
                                "incall_recording_consent_confirm",
                            ),
                        ) {
                            Text(stringResource(R.string.recording_consent_confirm))
                        }
                    },
                    dismissButton = {
                        TextButton(
                            onClick = {
                                eventsSink.press(InCallTags.RECORDING_CONSENT_CANCEL)
                                showRecordingConsent = false
                            },
                            modifier = Modifier.testTag(
                                "incall_recording_consent_cancel",
                            ),
                        ) {
                            Text(stringResource(R.string.recording_consent_cancel))
                        }
                    }
                )
            }
        }
    }

    /** A browser launch belongs to the original ringing call, even after an unlock prompt. */
    private fun openSpamPage(call: UnifiedCallInfo, page: String) {
        fun openIfRinging() {
            if (isFinishing || isDestroyed) return
            val coordinator = EvenStevenApp.instance.callCoordinator
            call.openSpamPageIfCurrent(
                page, coordinator.callState.value.primaryCall,
                coordinator.cellularCallManager::spamPagePresentation,
            ) { url ->
                // Keep the call on the back stack even if no browser can open the page.
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
                } catch (_: android.content.ActivityNotFoundException) {
                    return@openSpamPageIfCurrent
                } catch (_: SecurityException) {
                    return@openSpamPageIfCurrent
                }
            }
        }
        val lock = getSystemService(KeyguardManager::class.java)
        if (lock?.isKeyguardLocked == true) {
            lock.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = openIfRinging()
            })
        } else {
            openIfRinging()
        }
    }

    // #967: while this screen is up the ringing call needs no heads-up banner.
    override fun onStart() {
        super.onStart()
        IncomingCallUiVisibility.visible.value = true
    }

    override fun onStop() {
        if (!isChangingConfigurations) IncomingCallUiVisibility.visible.value = false
        // #1582: the in-call Activity can be stopped/detached when the user opens
        // another app in a NEW TASK (e.g. Settings started with FLAG_ACTIVITY_NEW_TASK)
        // while the SIP video call is still active. Rebind the kept preview texture so
        // Linphone keeps a live local camera preview target after the window detach.
        val primary = EvenStevenApp.instance.callCoordinator.callState.value.primaryCall
        if (!InCallLogic.shouldUnbindVideoWindowsOnDestroy(primary)) {
            window.decorView.post {
                EvenStevenApp.instance.callCoordinator.rebindSipVideoWindows()
            }
        }
        super.onStop()
    }

    // #1249 F2: snapshot the verdict when leaving, so the return recheck can see
    // a boundary flip that happened while away (revoke before/during the leave).
    override fun onPause() {
        super.onPause()
        micGrantedPauseSnapshot =
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
    }

    override fun onResume() {
        super.onResume()
        org.evensteven.phone.service.SipForegroundService.onAppVisible(this)
        // #1221: returning from App info with the microphone granted must
        // re-read the permission here (notice clears, FGS type re-asserted by
        // onAppVisible above).
        micRecheckBump?.invoke()
        // #1249 F2: the away interval cannot prove the permission stayed granted
        // throughout; recheck the boundary before the seam may skip on the
        // previous-grant marker (revoke+regrant while away must reopen once more).
        micGrantResumeRecheck()
        // #1221 reopen: a grant while away (App info / settings) with a live SIP
        // call re-initializes capture on the RUNNING call too; the coordinator
        // cache makes this exactly-once per grant even when onResult already
        // handled the same grant.
        micGrantReopenSeam()
        // #1249mic P2: the resume pass consumed (or skipped past) the grant
        // seam; the consumed-dialog-grant guard must not outlive this pass.
        micGrantConsumedByResult = false
    }

    /**
     * #1221 reopen seam: RECORD_AUDIO is granted right now — if a SIP call is
     * live (answering/active/held), rebuild capture on the RUNNING call before
     * the notice may clear. Wording honesty (#1249mic2): nothing clears or
     * claims sound on Invoked alone — [Invoked] arms the host-side sound-count
     * watch and the notice clears only after microphone sound was counted
     * (flow PROVEN); [Refused] or a dead flow keeps the honest silent-safe
     * Option-B state instead. Without a live SIP call nothing is invoked (no
     * engine call, no notice state).
     */
    private fun micGrantReopenSeam() {
        micGrantReopenConsumed = false
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            micGrantedPrev = false
            return
        }
        // only a false->true transition re-opens: a call answered with the
        // permission already in place must not restart capture on resume
        // (control); revoke->grant cycles re-enter through the false side.
        if (micGrantedPrev == true) return
        micGrantedPrev = true
        val primary = EvenStevenApp.instance.callCoordinator.callState.value.primaryCall ?: return
        if (primary.transportType != CallTransportType.SIP) return
        if (primary.phase !in setOf(CallPhase.CONNECTING, CallPhase.ACTIVE, CallPhase.ON_HOLD)) return
        micReopenOutcomeCallId = primary.callId
        micReopenOutcome = MicReopenOutcome.PENDING
        micGrantReopenConsumed = true
        val result = EvenStevenApp.instance.callCoordinator.reopenMicCaptureOnGrant(primary.callId)
        micReopenOutcome = MicReopenOutcome.from(result)
        micRecheckBump?.invoke()
    }

    // #1249 F1: the stored reopen outcome gates only the call it belongs to.
    private fun micReopenOutcomeFor(primary: UnifiedCallInfo?): MicReopenOutcome? =
        micReopenOutcome.takeIf { micReopenOutcomeCallId == primary?.callId }

    /**
     * #1249 F2: recheck the permission boundary across the away interval before
     * the grant seam may skip on the previous-grant marker. A verdict flip while
     * away (either side) forgets the per-call reopen cache and the marker exactly
     * like an observed loss would; equal verdicts cannot prove continuity, so a
     * Settings/App-info leave invalidates the marker instead of skipping a
     * revoked interval (control stays for plain background/resume cycles).
     */
    private fun micGrantResumeRecheck() {
        val snapshot = micGrantedPauseSnapshot ?: return
        micGrantedPauseSnapshot = null
        val fresh =
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        val live = EvenStevenApp.instance.callCoordinator.callState.value.primaryCall
        val forget =
            live?.takeIf { it.transportType == CallTransportType.SIP }?.callId
        val settingsLeave = org.evensteven.phone.ui.MicGrantLeaveWatch.takeArmed()
        if (fresh && fresh == snapshot && !settingsLeave) return
        // #1249mic P2: the permission result may consume the dialog grant before
        // onResume; the same grant's denied->granted flip must not reset its
        // exactly-once marker or the resume seam re-opens capture twice for one
        // grant (two rebuilds, duplicated mic_reopen log). A distinct
        // revoke+regrant keeps reopening once more (flag cleared on observed
        // loss; a Settings/App-info leave still invalidates).
        if (fresh && snapshot == false && micGrantConsumedByResult && !settingsLeave) {
            micGrantConsumedByResult = false
            return
        }
        micGrantedPrev = false
        micReopenOutcome = null
        micReopenOutcomeCallId = null
        forget?.let { EvenStevenApp.instance.callCoordinator.micReopenReset(it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleActionIntent(intent)
    }

    override fun onDestroy() {
        val primary = EvenStevenApp.instance.callCoordinator.callState.value.primaryCall
        if (InCallLogic.shouldUnbindVideoWindowsOnDestroy(primary)) {
            EvenStevenApp.instance.callCoordinator.setSipVideoWindows(null, null)
        }
        releaseProximityLock()
        super.onDestroy()
    }

    private fun handleActionIntent(intent: Intent?) {
        when (intent?.action) {
            CallActionReceiver.ACTION_ANSWER -> {
                val (callId, transport) = intent.notificationTarget() ?: return
                EvenStevenApp.instance.callCoordinator.answerCurrentOrById(callId, transport)
            }
            CallActionReceiver.ACTION_ANSWER_WITH_VIDEO -> {
                val (callId, transport) = intent.notificationTarget() ?: return
                EvenStevenApp.instance.callCoordinator.answerCurrentOrById(callId, transport, withVideo = true)
            }
        }
    }

    private fun configureLockScreenFlags() {
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun acquireProximityLock() {
        runCatching {
            if (proximityWakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                if (pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
                    proximityWakeLock = pm.newWakeLock(
                        PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK,
                        "EvenSteven:Proximity"
                    ).apply { setReferenceCounted(false) }
                }
            }
            if (proximityWakeLock?.isHeld == false) {
                proximityWakeLock?.acquire(60 * 60 * 1000L)
            }
        }
    }

    private fun releaseProximityLock() {
        runCatching {
            if (proximityWakeLock?.isHeld == true) {
                proximityWakeLock?.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
            }
        }
    }

    /** #840: window/proximity teardown before the finish guard finishes the activity. */
    private fun finishInCallUi() {
        if (org.evensteven.phone.BuildConfig.DEBUG) {
            Log.i("EvenStevenCallUi", "finishing: primaryCall became null")
        }
        EvenStevenApp.instance.callCoordinator.setSipVideoWindows(null, null)
        releaseProximityLock()
    }
}

/**
 * #750: non-modal in-call notice (replaces the removed blocked-call dialog).
 * One short inline card with a Close action; never a dialog.
 */
@Composable
private fun InCallNoticeBanner(
    message: String,
    onDismiss: () -> Unit,
    kind: String = "notice"
) {
    Surface(
        shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag("in_call_${kind}_banner")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                // The far end chooses the reason text; it must not fill the screen.
                maxLines = if (kind == "failure") 2 else 4,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("in_call_${kind}_close")
            ) {
                Text(stringResource(R.string.close))
            }
        }
    }
}

/**
 * #833: with [ownSpace] the notices push the call screen down, so they lie over
 * none of its buttons. Otherwise they lie on top and leave its size alone.
 */
@Composable
private fun NoticesAboveCall(
    ownSpace: Boolean,
    screen: @Composable () -> Unit,
    notices: @Composable () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .then(if (ownSpace) Modifier.statusBarsPadding() else Modifier)
    ) {
        Column(
            modifier = Modifier
                .zIndex(1f)
                .layout { measurable, constraints ->
                    val placeable = measurable.measure(constraints)
                    layout(placeable.width, if (ownSpace) placeable.height else 0) { placeable.place(0, 0) }
                }
                .statusBarsPadding()
        ) { notices() }
        Box(modifier = Modifier.weight(1f)) { screen() }
    }
}
