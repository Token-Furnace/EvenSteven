package org.evensteven.phone.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.KeyguardManager
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.telecom.DisconnectCause
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R
import org.evensteven.phone.data.CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY
import org.evensteven.phone.messaging.screenIncomingInternetText
import org.evensteven.phone.screening.ScreeningOutcome
import org.evensteven.phone.data.screeningConfig
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.RingSettingsRepository
import org.evensteven.phone.diagnostics.EvenStevenCallEventStream
import org.evensteven.phone.diagnostics.ShownPictureProbe
import org.evensteven.phone.diagnostics.EvenStevenEvents
import org.evensteven.phone.diagnostics.EvenStevenEventStreamGate
import org.evensteven.phone.data.routingPolicy
import org.evensteven.phone.data.SimInventory
import org.evensteven.phone.data.SimRepository
import org.evensteven.phone.data.SipAccountRepository
import org.evensteven.phone.data.UnifiedCallLogRepository
import org.evensteven.phone.data.RECORDINGS_DIR_NAME
import org.evensteven.phone.data.discardRecordingPartial
import org.evensteven.phone.data.holdStopsRecording
import org.evensteven.phone.data.publishRecording
import org.evensteven.phone.data.recordingDeleteTarget
import org.evensteven.phone.diagnostics.EvenStevenCallDiff
import org.evensteven.phone.diagnostics.EvenStevenCallSignal
import org.evensteven.phone.diagnostics.EvenStevenEndReason
import org.evensteven.phone.lab.LabAudioPolicy
import org.evensteven.phone.lab.LabAudioRegistry
import org.evensteven.phone.messaging.IncomingSipText
import org.evensteven.phone.messaging.SipTextKept
import org.evensteven.phone.model.PeerIdentity
import org.evensteven.phone.service.LiveCaptionsSupport
import org.evensteven.phone.messaging.providerThreadAddress
import org.evensteven.phone.messaging.ProviderMedia
import org.evensteven.phone.messaging.ProviderMessageService
import org.evensteven.phone.messaging.ProviderSendPolicy
import org.evensteven.phone.messaging.SipMessageOutcomePolicy
import org.evensteven.phone.messaging.VoipMessageRepository
import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.phone.messaging.VoipMsRecipientGuard
import org.evensteven.phone.model.FailedCallFacts
import org.evensteven.phone.model.FailedCallTarget
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.evensteven.phone.sms.eligibility.carrierSendProblem
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CaptionPlan
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.model.ClosedTranscript
import org.evensteven.phone.model.LocalHoldState
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimServiceState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.qualityLine
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.UnifiedCallState
import org.evensteven.phone.model.VideoFailure
import org.evensteven.phone.model.resolveLegacy
import org.evensteven.phone.model.labelKey
import org.evensteven.phone.model.registrationStateLabelRes
import org.evensteven.phone.model.LiveCaptions
import org.evensteven.phone.model.NoCaptionsReason
import org.evensteven.phone.telecom.CallPeers
import org.evensteven.phone.telecom.ContactNames
import org.evensteven.phone.telecom.callerIdLine
import org.evensteven.phone.ui.ring.RingAccountKeys
import org.evensteven.phone.ring.RingCall
import org.evensteven.phone.ui.ring.RingPolicy
import org.evensteven.phone.ring.RingSilenceEcho
import org.evensteven.phone.ui.ring.RingTransport
import org.evensteven.phone.labcontrol.LabControl
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.LookupBudget
import org.evensteven.phone.screening.RejectReason
import org.evensteven.phone.screening.ScreeningDecision
import org.evensteven.phone.screening.SipCaller
import org.evensteven.phone.screening.scamcallcheck.LineLookupConsent
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckCaller
import org.evensteven.phone.scamcallcheck.ScamCallCheckLineConsent
import org.evensteven.phone.scamcallcheck.ScamCallCheckLookups
import org.evensteven.phone.scamcallcheck.clearLookupHomeCountry
import org.evensteven.phone.spamlist.spamListHits
import org.evensteven.phone.spamlist.spamWarning
import org.evensteven.phone.telecom.homeCountry
import org.evensteven.phone.telecom.screeningIdentity
import org.evensteven.phone.telecom.screeningIdentityAcrossSimCountries
import org.evensteven.phone.telecom.simLookupHomeCountries
import org.evensteven.phone.routing.AndroidEmergencyDetector
import org.evensteven.phone.routing.CallRouter
import org.evensteven.phone.routing.ListTapDecision
import org.evensteven.phone.routing.RouteDecision
import org.evensteven.phone.routing.RouteError
import org.evensteven.phone.routing.RouteResult
import org.evensteven.phone.routing.TapSource
import org.evensteven.phone.sip.BluetoothAudioRoutePolicy
import org.evensteven.phone.sip.BluetoothHeadsetNoticePolicy
import org.evensteven.phone.sip.BluetoothQuickReturn
import org.evensteven.phone.sip.HeadsetStatusRecorder
import org.evensteven.phone.sip.CauseChain
import org.evensteven.phone.sip.CertDateClockSkew
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.DtmfPolicy
import org.evensteven.phone.sip.EncryptionGuard
import org.evensteven.phone.sip.EngineBinding
import org.evensteven.phone.sip.EngineChoiceParser
import org.evensteven.phone.sip.EngineSelection
import org.evensteven.phone.sip.IncomingAccountSnapshot
import org.evensteven.phone.sip.CallProblem
import org.evensteven.phone.sip.CallQualityStore
import org.evensteven.phone.sip.CallQualitySummary
import org.evensteven.phone.sip.MediaHealthMonitor
import org.evensteven.phone.sip.MicReopenRefusal
import org.evensteven.phone.sip.MicReopenResult
import org.evensteven.phone.sip.OwnNetworkLossGrace
import org.evensteven.phone.sip.SilentMicWatch
import org.evensteven.phone.sip.VideoHealthMonitor
import org.evensteven.phone.sip.VideoHealthState
import org.evensteven.phone.sip.MediaHealthState
import org.evensteven.phone.sip.Selection
import org.evensteven.phone.sip.SipEndReason
import org.evensteven.phone.sip.SipEngine
import org.evensteven.phone.sip.SipEngineFactoryRegistry
import org.evensteven.phone.sip.SipEngineKind
import org.evensteven.phone.sip.Transcriber
import org.evensteven.phone.sip.TranscriptionEngine
import org.evensteven.phone.sip.UnavailableReason
import org.evensteven.phone.sip.VoipEngineListener
import org.evensteven.phone.sip.isFailureClass
import org.evensteven.phone.sip.offersCallAgain
import org.evensteven.phone.sip.pendingFailureAfter
import org.evensteven.phone.sip.parseReasonHeader
import org.evensteven.phone.sip.toMediaActivitySample
import org.evensteven.phone.telecom.CellularCallManager
import org.evensteven.phone.telecom.CellularCallsSnapshot
import org.evensteven.phone.telecom.SipTelecomHelper
import org.evensteven.phone.telecom.VoipConnection
import org.evensteven.phone.ui.CallPlacementResult
import org.evensteven.phone.ui.incall.InCallActivity
import org.evensteven.phone.ui.incall.MicReopenFlow
import org.evensteven.phone.ui.incall.bluetoothRoutePermitted
import org.evensteven.phone.ui.incall.recordingTileEnabled
import org.evensteven.events.EvenStevenEventDispatcher
import java.io.File
import org.evensteven.counterjoin.Analysis
import org.evensteven.counterjoin.CjStatus
import org.evensteven.counterjoin.CounterJoinOfferState
import org.evensteven.counterjoin.CounterJoinPacer
import org.evensteven.counterjoin.CounterJoinProgress
import org.evensteven.counterjoin.CounterJoinRequest
import org.evensteven.counterjoin.CounterJoinSender
import org.evensteven.counterjoin.CounterJoinSequencer
import org.evensteven.counterjoin.CounterJoinSplitSeam
import org.evensteven.counterjoin.Plan
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * #489 P5 refusal decision: a lab-API-originated dial of an
 * emergency number is refused, while the same number dialed by touch keeps
 * the existing emergency handling (cellular emergency routing).
 *
 * Every number the dial string can reach is put to the platform [isEmergency]
 * detector (see [CallRouter.reachesEmergencyNumber]). A blank string is never
 * emergency.
 * Pure so it is unit-testable without the Android framework.
 */
internal fun shouldRefuseLabEmergency(
    number: String,
    labOriginated: Boolean,
    isEmergency: (String) -> Boolean
): Boolean = labOriginated && CallRouter.reachesEmergencyNumber(number, isEmergency)

/**
 * The app may end a call by itself only when it is not an emergency call.
 * Silence proves nothing there: the caller may be unable to speak, and the
 * other side may still hear them. Only the user or the far end hangs up.
 */
internal fun mayAppEndCall(info: UnifiedCallInfo, isEmergency: (String) -> Boolean): Boolean =
    !CallRouter.reachesEmergencyNumber(info.remoteNumber, isEmergency)

/**
 * The line a one-shot emergency retry should try. Only a SIP attempt can be
 * retried on another line, and only when the fail line is configured and
 * differs from the attempted line. Pure so the fallback rules are testable
 * without Android.
 */
internal fun emergencyRetryLine(
    isEmergency: Boolean,
    remoteOriginated: Boolean,
    attemptedLineId: CallLineId?,
    failLine: CallLineId?,
    alreadyRetried: Boolean
): CallLineId? =
    if (isEmergency && !remoteOriginated && !alreadyRetried &&
        attemptedLineId is CallLineId.Sip && failLine != null && failLine != attemptedLineId
    ) failLine else null

/**
 * Pure gate for a later (post-end) emergency retry: an outgoing, never-connected
 * emergency SIP call that ended locally-cleanly may be retried once on the fail
 * line. [alreadyRetried] is the per-number consumed flag.
 */
internal fun mayRetryEmergencyAfterEnd(
    isOutgoing: Boolean,
    isEmergency: Boolean,
    locallyEnded: Boolean,
    neverConnected: Boolean,
    attemptedLineId: CallLineId?,
    failLine: CallLineId?,
    alreadyRetried: Boolean
): Boolean =
    isOutgoing && isEmergency && !locallyEnded && neverConnected &&
        emergencyRetryLine(true, false, attemptedLineId, failLine, alreadyRetried) != null

/**
 * UI surface for an emergency call that could not be placed (or whose retry
 * was refused). The coordinator publishes one fallback; the UI decides how to
 * present it. Never a silent failure.
 */
data class EmergencyFallbackUi(
    val number: String,
    val reason: String,
    val triedPickedLineLabel: String?
)

// #833 Shri decision 27 Dec: end an unanswered internet (SIP) call itself 90 s
// after ringing started. Android's carrier default ringback limit is
// KEY_RINGBACK_TIMER_MILLIS_INT = 90000 (com.android.server telecom carrier
// config; confirmed 90 s with Shri, issue #833 comment 8133079551), so the app
// matches the behavior users are accustomed to on the carrier default. The
// message number follows this real time limit (seconds = ms / 1000).
internal const val RINGBACK_TIMER_MILLIS_INT = 90_000L

/**
 * Central coordinator uniting Cellular (GSM/VoLTE/VoWiFi/CDMA via InCallService)
 * and SIP (SipEngine + Self-Managed ConnectionService) behind strict fail-closed routing.
 */
private const val BLUETOOTH_HEADSET_TICK_MS = 500L

class UnifiedCallCoordinator(
    private val context: Context,
    private val simRepository: SimRepository,
    private val sipAccountRepository: SipAccountRepository,
    private val settingsRepository: SettingsRepository,
    private val ringSettingsRepository: RingSettingsRepository,
    private val callLogRepository: UnifiedCallLogRepository,
    val glyphManager: NothingGlyphManager,
    private val voipMessageRepository: VoipMessageRepository? = null,
    private val providerMessages: ProviderMessageService? = null,
    /**
     * Injected SIP engine factory map (issues #22/#47). [EvenStevenApp]
     * passes the factories this build actually bundles (today: Linphone
     * wired; BARESIP registered fail-closed — its native library is
     * build-staged and unavailable builds surface an explicit error).
     * The map keys are the
     * availability set: an explicit persisted choice for a kind with no
     * entry here is unavailable, surfaces a user-visible error, and never
     * falls back to another engine kind or reroutes to a cellular line.
     * An empty map means no provider: likewise fail-closed.
     */
    sipEngineFactories: Map<SipEngineKind, (VoipEngineListener) -> SipEngine> = emptyMap(),
    /** #747: splits long texts for a plain SIP line; null keeps the single MESSAGE. */
    private val counterJoinSplitSeam: CounterJoinSplitSeam? = null,
    /** #834 NPU gate: live captions only on phones with a supported NPU. */
    private val captionsSupported: () -> Boolean = LiveCaptionsSupport::supported,
) : VoipEngineListener {

    private val engineFactoryRegistry = SipEngineFactoryRegistry(sipEngineFactories)

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val telecomManager = appContext.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
    val emergencyDetector = AndroidEmergencyDetector(appContext)
    val sipTelecomHelper = SipTelecomHelper(appContext)

    /**
     * #844: the single incoming-ring owner for both transports. Plays the
     * per-account tone/vibration resolved by the pure RingPolicy and is
     * stopped on answer/decline/end. Declared before the cellular manager
     * because that manager receives it.
     */
    val incomingRing = IncomingRingController(appContext, ringSettingsRepository)

    val cellularCallManager = CellularCallManager(
        context = appContext,
        simRepository = simRepository,
        settingsRepository = settingsRepository,
        incomingRing = incomingRing,
        glyphManager = glyphManager,
        onCallLogDirty = { callLogRepository.refreshAll() },
        onCellularAnsweredWhileSipActive = { pauseActiveSipCallIfAny() },
        // #1230: ring-time mute-arm seeding (snapshot + muted-since-ring
        // latch) for every incoming SIM call, quiet or silent screening
        // included, invoked from CellularCallManager.onCallAdded before the
        // already-answered-at-add funnel can fire. This replaces the old
        // ring-time snapshot that rode onCellularIncomingWhileSipActive
        // (renamed on main to the answer-time callback above, whose pause
        // stays answer-time only): the seed carries no pause.
        onSimRingMuteSeed = {
            // #1230 D2: seed BOTH live SIP slots, each by its own mute state —
            // a muted leg demoted to secondary by promotion must not be missed
            // (promotion copies isMuted onto the promoted front, mirroring the
            // engine-global mic truth #1064/#1238, so both slots are judged).
            // #1230 D4: also seed legs unmuted only moments ago (artefact
            // unmute already applied before a late-bind already-answered add):
            // the single-site unmute stamp is fresh (< WINDOW), so the funnel
            // exclusion (stamp older than window) does not protect it and the
            // re-assert still fires; a genuine unmute that old is inside the
            // racing window and dropped fail-safe per #1207.
            val now = SystemClock.elapsedRealtime()
            val mutedIds = listOfNotNull(_sipActiveCall.value, _sipSecondaryLeg.value)
                .filter { leg ->
                    leg.isMuted ||
                        sipLastUnmuteApplyAtMs[leg.callId]?.let { now - it < AnswerFlipCooldown.WINDOW_MS } == true
                }.map { it.callId }.toSet()
            simRingMutedSipCallIds = mutedIds
            seedMutedSinceRingLatch(mutedIds)
        },
        // #1230 gap A hygiene: a SIM call that stopped ringing without an
        // answer never reaches the funnel, so its ring-time arms are cleared
        // here instead of going stale until the next ring.
        onSimRingEnded = { clearSimRingMuteArms() },
        sipRings = { _sipActiveCall.value?.ringsAloud == true },
        screeningOf = { createdMs, line ->
            val app = EvenStevenApp.instance
            app.screenedSimCalls.screeningOf(createdMs, line, app.screeningCoordinator::decideForSim)
        },
        onScreened = callLogRepository::recordScreenedSimCall,
        onScreenedDeclined = callLogRepository::forgetScreenedSimCall,
        onMergeRefused = {
            val transportName = CallTransportType.CELLULAR.name
            onSipLog("mergeConference refused: transport=" + transportName)
        },
        onCellularCallFailure = { chain, target ->
            // Category-only log: transport only, no codes/text here (codes
            // are logged at the capture boundary in CellularCallManager).
            onSipLog("cellular_call_failure transport=CELLULAR")
            reportCallFailure(chain, target)
            // #833 b-fix3 defect 4 carry one-liner: persist the captured chain
            // so the read-side FAILED join annotates the outgoing system row
            // (Recents FAILED row reason + code). Annotation only.
            callLogRepository.noteCallFailure(chain)
        },
        onSimCallAnswered = { onSimCallAnsweredTransition() }
    )

    // #834: per-call captions pipelines (per-leg queue + drain threads +
    // active backend + store). Empty and untouched while captions and the
    // debug tap are off: the default-off path stays byte-identical.
    private val captionPipelines = ConcurrentHashMap<String, CaptionPipeline>()

    // #834: call-epoch generation shared by every captions pipeline. Bumped on
    // connect, hold/resume boundaries, engine rebind and call end; the queue
    // tags chunks with it and the store drops stale generations.
    private val captionGeneration = AtomicLong(0L)

    // #834: coordinator-owned live captions model for the in-call screen
    // (DESIGN-C 2.3). null = captions inactive for the primary call. It is a
    // separate StateFlow, never a UnifiedCallInfo field: partials change
    // word-by-word and must not recompose the whole call-state tree; the
    // coordinator is process-scoped so the model survives lock/background.
    private val _liveCaptions = MutableStateFlow<LiveCaptions?>(null)
    val liveCaptions: StateFlow<LiveCaptions?> = _liveCaptions.asStateFlow()

    // #834: phase-aware captions marker for the ongoing-call notification
    // (DESIGN-C 5.5). Never carries transcript text.
    private val _captionsActive = MutableStateFlow(false)
    val captionsActive: StateFlow<Boolean> = _captionsActive.asStateFlow()

    // #834: bounded end-of-call drain completion per call, consumed by the
    // call-history row write so the row lands with its finished transcript.
    private val captionFinalizeFutures = ConcurrentHashMap<String, CompletableFuture<ClosedTranscript?>>()

    // #834 slow phones: how each live call is captioned.
    private val slowPhoneCalls = SlowPhoneCalls(
        choice = { settingsRepository.slowPhoneCaptions() },
    )
    val captionPlans: StateFlow<Map<String, CaptionPlan>> get() = slowPhoneCalls.plans

    private val callsWithoutCaptions = CallsWithoutCaptions()
    val noCaptionsReasons: StateFlow<Map<String, NoCaptionsReason>> get() = callsWithoutCaptions.reasons

    private fun captioningCalls(): Set<String> = captionPipelines.filterValues { it.isCaptioning }.keys

    // NPU-transcript spike debug WAV sink above the port; inert unless the dev
    // toggle is on (no file I/O while disabled). Kept as a separate debug-WAV
    // toggle from the product captions setting: it is an offline audio aid,
    // not a user-facing feature.
    private val transcriptTap = TranscriptTap(
        storageDir = File(appContext.filesDir, "transcript_tap"),
        enabled = { settingsRepository.isTranscriptTapEnabled() }
    )

    private var engine: SipEngine? = null
    private var engineInitError: String? = null
    // #1221 reopen: per-call outcome of the mid-call-grant capture reopen, so a
    // repeat grant handling for the same call returns the cached result instead
    // of invoking the engine twice (cleared by micReopenReset on permission loss).
    private val micReopenedByCall = mutableMapOf<String, MicReopenResult>()
    // #1249mic suggestion 2: the reopen lever running (Invoked) alone never
    // clears the notice any more — the notice clears only after microphone sound
    // was counted host-side within the watch window (PROVEN). While the watch is
    // unresolved the notice stays; a lever that ran without counted sound after
    // one retry resolves DEAD (Option-B honest persisted card).
    private val micReopenWatchJobs = mutableMapOf<String, Job>()
    private val micReopenRetried = mutableSetOf<String>()
    private val micReopenResolved = mutableSetOf<String>()
    // #1249mic words blocker 1: last engine stats sample per watched call, so the
    // UI can suppress the failure card while microphone sound is really going out.
    private val micReopenLastStats = mutableMapOf<String, SipCallStatsSnapshot>()
    private val _micReopenFlow = MutableStateFlow(MicReopenFlow.PROVEN)
    private var micReopenFlowCallId: String? = null
    val micReopenFlow: StateFlow<MicReopenFlow> = _micReopenFlow.asStateFlow()

    /** Raw category of the last engine failure, shown under a text's error (#864). */
    private var engineInitReason: String = "SIP_ENGINE_UNAVAILABLE"
    // Log token for the current engine instance (e.g. "linphone"); set on
    // successful construction, cleared on disposal. Used for category-only logs.
    private var engineLogToken: String? = null
    // Kind of the current engine instance; paired with engineLogToken.
    // Backed by a StateFlow so the settings sheet observes the active engine
    // (issue #47) without polling or a parallel selector.
    private val _activeEngineKind = MutableStateFlow<SipEngineKind?>(null)

    // Last unavailable selection key (rawPresent + raw + available) already
    // latched/logged in ensureEngine; internal only — the raw stored value
    // is never logged. Reset whenever a call resolves Selected.
    private var lastUnavailableSelectionKey: Triple<Boolean, String?, Set<SipEngineKind>>? = null

    // Last switch decision key (decision, currentKind, hasActiveOrPendingCall)
    // already logged for the running engine; category-only, no raw stored value.
    private var lastEngineSwitchDecisionKey: Triple<EngineSelection.EngineSwitchDecision, SipEngineKind, Boolean>? = null

    /** Thread key on screen now, null while the activity is stopped (#1155). Its texts are read at once, without a notice. */
    @Volatile
    var activeMessageThreadKey: String? = null

    private val sipConnections = HashMap<String, VoipConnection>()
    private var incomingSipUiShownForCallId: String? = null

    // #55 tombstone: keys of ended SIP calls, bounded FIFO. A duplicate or
    // delayed incoming callback reusing an ended key must never resurrect
    // the call (re-ring, re-report to Telecom) after cancellation/end.
    private val endedSipCallKeys = object : LinkedHashSet<String>() {
        override fun add(element: String): Boolean {
            val added = super.add(element)
            while (size > ENDED_SIP_CALL_KEY_CAP) {
                val eldest = iterator().next()
                remove(eldest)
                // #49 fix: the INVITE pin record lives exactly as long as its
                // tombstone, so history/rebuild keep the pins for every ended
                // key that is still remembered and drop them with the key.
                publishedSipCallPins.remove(eldest)
            }
            return added
        }
    }

    // #1371: SIP Call-IDs of refused-busy second calls already recorded as
    // missed/blocked, bounded FIFO. Prevents double-record when a lib
    // early-refusal report and any other path describe the same INVITE.
    private val recordedBusyDeclinedCallIds = object : LinkedHashSet<String>() {
        override fun add(element: String): Boolean {
            val added = super.add(element)
            while (size > ENDED_SIP_CALL_KEY_CAP) {
                val eldest = iterator().next()
                remove(eldest)
            }
            return added
        }
    }

    private val pendingSipOutgoing = PendingSipOutgoing(SystemClock::elapsedRealtime)
    /**
     * #844/#827: the SIP call the app put on hold because the user answered a
     * waiting SIM call; the user did not park it themselves. Set only at answer
     * time, never when the SIM call merely rings. Until it is resumed, or the
     * user parks it or the SIM call.
     */
    private var sipParkedByApp: String? = null

    private val pendingHolds = PendingHoldRequests(SystemClock::elapsedRealtime)

    /**
     * #1355: Telecom asked to hold SIP while a SIM call was only ringing.
     * We reported STATE_HELD to Telecom immediately (so it can answer the SIM)
     * but did NOT hold the engine (so SIP stays live both ways, #827).
     * The engine hold is applied once the SIM is actually answered; if the
     * SIM ends unanswered / is replaced, the park is cleared and Telecom is
     * told ACTIVE again. Re-armed while the parked SIM is still ringing; the
     * overall bound is [PARKED_TELECOM_HOLD_MAX_MS].
     */
    private data class ParkedTelecomHold(
        val sipCallId: String,
        val ringingSimCallId: String?,
        val token: Long
    )

    private var parkedTelecomHold: ParkedTelecomHold? = null
    private var parkedTelecomHoldToken: Long = 0L
    private var parkedTelecomHoldWatchdogJob: Job? = null
    private var parkedTelecomHoldStartedAtMs: Long = 0L
    private val PARKED_TELECOM_HOLD_TIMEOUT_MS = 30_000L
    private val PARKED_TELECOM_HOLD_MAX_MS = 5 * PARKED_TELECOM_HOLD_TIMEOUT_MS

    // #489 T3/#624 HOLD rework: runtime master switch (pref, OFF by default) is
    // the single source of truth, consulted before every emission (see
    // EvenStevenCallEventStream) in every variant. One Stats line per second
    // while a SIP call is non-idle, frame watchdog polled every 500 ms while
    // video is active.
    private val evenStevenEventDispatcher = EvenStevenEvents.dispatcher
    private val evenStevenEventStream = EvenStevenCallEventStream(
        dispatcher = evenStevenEventDispatcher,
        isEnabled = {
            EvenStevenEventStreamGate.enabled(settingsRepository.current.debugEventStreamEnabled)
        },
    )

    // #532: an engine may report a refused video upgrade synchronously inside
    // the toggle call (baresip port error, linphone update rc). The sequence
    // token lets the post-call optimistic commit detect that the rejection
    // callback already reverted the state; the captured pre-toggle local flag
    // is what the revert restores (remote video is kept independently).
    // Stale/duplicate rejections and call-end cleanup live in the tracker.
    private val videoToggles = SipVideoToggleTracker()

    // #750 Part B follow-up (B2): per-call offer-epoch latch so the remote
    // video offer auto-decline goes out once per offer epoch even when the
    // engine re-reports the same offer (retransmit). Cleared when the offer
    // flag reports false and when the call ends.
    private val offerDeclineLatches = mutableMapOf<String, SipCallTransitions.OfferDeclineLatch>()

    // #449/#462: cross-transport continuations live in CrossTransportHoldTracker
    // (mirrors PendingHoldRequests): the second leg is never touched until the
    // first leg's hold is confirmed (or observed ON_HOLD for Telecom), and a
    // contingent outgoing dial rolls back when its hold expires unconfirmed.
    private val crossTransportHolds = CrossTransportHoldTracker(SystemClock::elapsedRealtime)

    private var lastPlacedKey: String? = null
    private var lastPlacedAtMs: Long = 0L

    // Per-number guard so an emergency call is never retried twice after end.
    private val emergencyRetryConsumed = mutableSetOf<String>()

    /**
     * Test-only cellular placement seam (issue #28 exact-handle automation).
     *
     * While set, a cellular placement hands the exact [PhoneAccountHandle]
     * and Telecom extras it would dial with to this hook instead of calling
     * [TelecomManager.placeCall]. Production never sets it; on-device
     * instrumentation installs it by reflection so an Exact explicit-handle
     * routing test can assert the placed identity without placing a real
     * call. The hook must not throw; an exception is reported as a failed
     * placement, exactly like a Telecom rejection.
     */
    @VisibleForTesting
    @Volatile
    internal var cellularPlacementHookForTest: ((PhoneAccountHandle, Uri, Bundle) -> Unit)? = null

    private val _accountStatuses = MutableStateFlow<Map<String, AccountStatus>>(emptyMap())
    val accountStatuses: StateFlow<Map<String, AccountStatus>> = _accountStatuses.asStateFlow()

    private val _sipActiveCall = MutableStateFlow<UnifiedCallInfo?>(null)
    internal val sipActiveCall: UnifiedCallInfo? get() = _sipActiveCall.value
    // #59 fix-4 staging: second SIP leg on the same account (mirrors _sipActiveCall confinement).
    private val _sipSecondaryLeg = MutableStateFlow<UnifiedCallInfo?>(null)

    // #49 fix: per-call INVITE pins keyed by callId. Written once when the
    // INVITE snapshot is first published (incoming/outgoing), read by
    // rebuildSipCallInfo after a slot loss, and kept through onCallEnded
    // until endedSipCallKeys evicts the key (see the eviction hook above).
    // History still reads the published snapshot only; this map is never a
    // history source, only the rebuild pin fallback.
    private val publishedSipCallPins = mutableMapOf<String, UnifiedCallInfo>()

    // ES-PEI23 SIP-REPAIR: fire-and-forget ScamCallCheck lookup arm fields. The
    // capture worker resolves caller identity off the engine callback thread;
    // per-call lifetime capture tokens fence stale captures against id reuse.
    private val sipSccCaptureExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "scc-sip-capture").apply { isDaemon = true }
    }
    private val sipSccCaptureGens = ConcurrentHashMap<String, Long>()
    private val sipScamCarries = mutableMapOf<String, org.evensteven.phone.model.ScamCallCheckCarry>()

    /**
     * #840: any live call leg or in-flight dial anywhere keeps the in-call UI
     * alive; a null primaryCall alone never means the call is over. Read by
     * InCallActivity's finish guard so a transient empty composed state over a
     * still-live leg cannot finish the in-call surface (and orphan the leg).
     */
    fun hasLiveCallLegs(): Boolean =
        _sipActiveCall.value != null ||
            _sipSecondaryLeg.value != null ||
            cellularCallManager.snapshot.value.primary != null ||
            cellularCallManager.snapshot.value.secondary != null ||
            pendingSipOutgoing.isBusy()

    // Issue #489 debug event stream: last snapshots seen by the diff collectors
    // and the sanitized terminal reason of a call that is about to leave the
    // model (the reason itself is transient, never part of UnifiedCallInfo).
    private var debugLastPrimaryCall: UnifiedCallInfo? = null
    private var debugLastSecondaryCall: UnifiedCallInfo? = null
    private var debugLastEngineKind: SipEngineKind? = null
    private val debugEndReasons = LinkedHashMap<String, String>()

    // #56: the route Android actually selected for the live voice stream,
    // sampled from AudioManager device state while a SIP call exists. Null
    // sides mean "unknown" and keep the engine-confirmed value in the display.
    private val _actualAudioRoutes = MutableStateFlow(ActualAudioRoutes())
    val actualAudioRoutes: StateFlow<ActualAudioRoutes> = _actualAudioRoutes.asStateFlow()

    // #56 slice 6: monotonic stamp (SystemClock.elapsedRealtime) of the newest
    // actual-routes emission, recorded on every emission that REACHES this
    // coordinator's onRoutes callback before publishing to the flow. The
    // provider dedupes same-value publishes before invoking onRoutes
    // (ActualAudioRouteProvider publish guard), so a same-value resample does
    // NOT renew the stamp: the settle window runs from the last value-changing
    // or force emission. Benign: on expiry the display falls back to
    // engine-confirmed/requested values, which in the settled same-value case
    // match the actual route anyway; a real platform change re-emits via
    // callback/resample and renews. Cleared/empty emissions reaching the
    // callback stamp too; age irrelevant while the actual sides are null.
    private var actualRoutesObservedAtElapsedMs: Long? = null

    /** Read-only observation stamp for the in-call UI age computation (#56 slice 6). */
    val actualRoutesObservedAtElapsedMsStamp: Long? get() = actualRoutesObservedAtElapsedMs

    // #831 D2: monotonic stamp (SystemClock.elapsedRealtime) of the newest
    // engine audio-route report ACCEPTED by this coordinator (onAudioRouteReported
    // past its dropped-report early return), so the UI can tell a fresh
    // confirmation from a pre-switch actual sample. Null before any accepted
    // report keeps the unstamped legacy display behaviour.
    private var audioRouteReportedAtElapsedMs: Long? = null

    /** Read-only report stamp for the in-call UI precedence rules (#831 D2). */
    val audioRouteReportedAtElapsedMsStamp: Long? get() = audioRouteReportedAtElapsedMs

    // #831 D2: monotonic stamp (SystemClock.elapsedRealtime) of the newest
    // audio-route request dispatch (selectSipAudioRoute / onSipAudioRouteUpdated),
    // so the confirmation-gap display can tell a fresh request from a stale echo.
    // Plumbing only: carried to the UI alongside the report stamp.
    private var audioRouteRequestedAtElapsedMs: Long? = null

    /** Read-only request-dispatch stamp for the in-call UI precedence rules (#831 D2). */
    val audioRouteRequestedAtElapsedMsStamp: Long? get() = audioRouteRequestedAtElapsedMs

    // #831 D2: whether the newest ACCEPTED engine report published UNAVAILABLE
    // (playback == null && capture == null, e.g. a stuck Bluetooth communication
    // device), which cleared confirmation. False before any accepted report.
    private var lastReportUnavailable: Boolean = false

    /** Read-only UNAVAILABLE flag of the newest accepted report (#831 D2). */
    val lastEngineReportUnavailable: Boolean get() = lastReportUnavailable

    private val actualRouteProvider = ActualAudioRouteProvider(
        audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    ) { routes ->
        // #56 slice 6: stamp every emission that reaches this onRoutes callback
        // before publishing to the flow, so any reader of the flow or the stamp
        // sees one consistent observation; the provider dedupes same-value
        // resamples before invoking this callback, so they never renew it.
        actualRoutesObservedAtElapsedMs = SystemClock.elapsedRealtime()
        _actualAudioRoutes.value = routes
        // Existing log seam only (no new transport): category names, never
        // device names or addresses.
        onSipLog(
            "audio_actual playback=${routes.playback?.name ?: "null"} " +
                "capture=${routes.capture?.name ?: "null"}"
        )
    }

    // Issue #59: primary callId held specifically to stage a second leg for
    // merge. Only this primary auto-resumes if the staged leg ends unmerged;
    // a manually held primary is never touched.
    private var mergeStagedPrimaryCallId: String? = null

    // #1050: callId of the ringing leg the user flipped to front with
    // Swap while both legs ring. The composer honors it only while both
    // legs still ring and the id matches a live leg (self-healing).
    private val ringingFrontCallId = MutableStateFlow<String?>(null)

    private val _sipLogs = MutableStateFlow<List<String>>(emptyList())
    val sipLogs: StateFlow<List<String>> = _sipLogs.asStateFlow()

    private val _sipLoggingEnabled = MutableStateFlow(true)
    val sipLoggingEnabled: StateFlow<Boolean> = _sipLoggingEnabled.asStateFlow()

    fun setSipLoggingEnabled(enabled: Boolean) {
        _sipLoggingEnabled.value = enabled
    }

    fun clearSipLogs() {
        _sipLogs.value = emptyList()
    }

    /**
     * #856: strict-error state carrying its own title. The default title
     * surface (the blocked-call dialog) was removed by #784, so the default
     * is null; Bluetooth refusals still pass the neutral title instead,
     * because a refused audio-route switch neither blocks the call nor
     * (except on the permission path) has an established cause.
     */
    data class StrictErrorState(
        val message: String
    )

    private val _lastCallError = MutableStateFlow<StrictErrorState?>(null)
    val lastCallError: StateFlow<StrictErrorState?> = _lastCallError.asStateFlow()

    // #833: the most recent failed outgoing call the user has not closed yet,
    // SIM and SIP alike. Written only by [reportCallFailure]: a newer failure
    // replaces it, a normal, missed or own-ended call does not.
    private val _lastCallFailure = MutableStateFlow<CauseChain?>(null)
    val lastCallFailure: StateFlow<CauseChain?> = _lastCallFailure.asStateFlow()
    private val _emergencyFallback = MutableStateFlow<EmergencyFallbackUi?>(null)
    val emergencyFallback: StateFlow<EmergencyFallbackUi?> = _emergencyFallback.asStateFlow()

    // #532: single-slot summary of the most recent ended SIP call (structured
    // seen/events remainder). One value, overwritten only by a callback for a
    // tracked call - not a second logger and not live call state. It is
    // process-lifetime most-recent (never cleared when a new call starts);
    // consumers order it by its end timestamps. Consumed by the seen
    // telemetry extension; fields the app cannot observe stay null.
    private val _lastSipEnd = MutableStateFlow<SipCallTransitions.CallEndSummary?>(null)
    val lastSipEnd: StateFlow<SipCallTransitions.CallEndSummary?> = _lastSipEnd.asStateFlow()

    // Localized unavailable/construction message for the engine-choice UI.
    // Sanitized only: the raw stored value and throwable text never enter it.
    private val _sipEngineError = MutableStateFlow<String?>(null)

    /**
     * SIP engine choice state for the settings sheet (issue #47): the
     * registry's available kinds, the running kind, the persisted request and
     * the localized error. Derived from existing state; no parallel selector.
     */
    val sipEngineSettings: StateFlow<SipEngineSettingsState> =
        combine(settingsRepository.settings, _activeEngineKind, _sipEngineError) { settings, active, error ->
            SipEngineSettingsState.of(
                raw = settings.sipEngineChoiceRaw,
                active = active,
                available = engineFactoryRegistry.availableKinds,
                error = error,
            )
        }.stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = SipEngineSettingsState(
                available = engineFactoryRegistry.availableKinds.sorted()
            )
        )

    private val timeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
    // #895: pending Telecom SELECT_PHONE_ACCOUNT request (another app placed a
    // call with no default SIM). UI shows the existing LinePickerDialog; selection
    // answers the Telecom call, dismiss disconnects it (fail closed).
    data class SelectPhoneAccountRequest(
        val callId: String,
        /** The number the waiting call is going to; blank when Telecom gives none. */
        val number: String,
        val candidateHandleIds: List<String>,
        val onSelected: (String) -> Unit,
        val onDismiss: () -> Unit,
    ) {
        /** True while the person was asked to unlock for this request (main thread only). */
        var unlockAsked = false
        /** True once that ended without an answer; then only a lit screen is asked again. */
        var leftWaiting = false
    }
    private val _selectPhoneAccountRequest = MutableStateFlow<SelectPhoneAccountRequest?>(null)
    val selectPhoneAccountRequest: StateFlow<SelectPhoneAccountRequest?> = _selectPhoneAccountRequest.asStateFlow()

    fun requestSelectPhoneAccount(
        callId: String,
        number: String,
        candidateHandleIds: List<String>,
        onSelected: (String) -> Unit,
        onDismiss: () -> Unit,
    ) {
        _selectPhoneAccountRequest.value = SelectPhoneAccountRequest(callId, number, candidateHandleIds, onSelected, onDismiss)
    }

    fun resolveSelectPhoneAccountRequest(handleId: String) {
        val req = _selectPhoneAccountRequest.value ?: return
        _selectPhoneAccountRequest.value = null
        Log.i("SimQuestion", "ended: SIM chosen")
        req.onSelected(handleId)
    }

    /** Ends the waiting call. [reason] goes to the log: no number, no name. */
    fun dismissSelectPhoneAccountRequest(reason: String) {
        val req = _selectPhoneAccountRequest.value ?: return
        _selectPhoneAccountRequest.value = null
        Log.i("SimQuestion", "ended: $reason")
        req.onDismiss()
    }

    /** The waiting call ended by itself: take its question away, nothing to answer. */
    fun clearSelectPhoneAccountRequest(callId: String) {
        if (_selectPhoneAccountRequest.value?.callId != callId) return
        _selectPhoneAccountRequest.value = null
        Log.i("SimQuestion", "ended: call ended by itself")
    }


    val availableLines: StateFlow<AvailableLinesSnapshot> = combine(
        simRepository.inventory,
        sipAccountRepository.accounts,
        _accountStatuses
    ) { inventory, sipAccounts, statuses ->
        UnifiedCallComposer.buildAvailableLines(inventory.lines, sipAccounts, statuses)
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = AvailableLinesSnapshot(emptyList(), emptyList())
    )

    /**
     * Issue #1262 (owner rule): after ONE refusal the video button is gone for
     * good, also after a restart: persist videoEnabled=false on the account.
     * The 'Video' switch in the line settings turns it back on. No in-memory
     * set as the only memory; when local video actually connects again the
     * refusal is lifted so video is offered again.
     */
    private fun recordVideoRefusedAccount(accountId: String) {
        val account = sipAccountRepository.getAccount(accountId) ?: return
        if (!account.videoEnabled) return
        sipAccountRepository.saveAccount(account.copy(videoEnabled = false))
    }

    private fun liftVideoRefusedAccount(accountId: String) {
        val account = sipAccountRepository.getAccount(accountId) ?: return
        if (account.videoEnabled) return
        sipAccountRepository.saveAccount(account.copy(videoEnabled = true))
    }

    /**
     * Issue #1262: whether [accountId]'s line may be offered video right now:
     * account video permission on, provider domain not audio-only, no recorded
     * media-rejected outgoing video invite. Live read; surfaces read the flows
     * for recomposition.
     */
    fun sipAccountCanOfferVideo(accountId: String?): Boolean {
        if (accountId.isNullOrBlank()) return false
        val account = sipAccountRepository.getAccount(accountId) ?: return false
        return account.videoEnabled &&
            !SipCallTransitions.isAudioOnlyProviderDomain(account.domain)
    }

    /**
     * Issue #1262: the same gate for a live call, honouring the INVITE-pinned
     * audio-only verdict exactly like [answerSipCall] does: pinned true refuses,
     * pinned false wins over a live domain edit, null falls back to the live
     * account domain read.
     */
    fun sipCallCanOfferVideo(info: UnifiedCallInfo?): Boolean {
        if (info == null) return false
        val pinned = info.pinnedAudioOnlyProvider
        if (pinned == true) return false
        val accountId = (info.lineId as? CallLineId.Sip)?.accountId
        if (accountId.isNullOrBlank()) return false
        val account = sipAccountRepository.getAccount(accountId) ?: return false
        if (!account.videoEnabled) return false
        val audioOnly = pinned ?: SipCallTransitions.isAudioOnlyProviderDomain(account.domain)
        return !audioOnly
    }

    val callState: StateFlow<UnifiedCallState> = combine(
        cellularCallManager.snapshot,
        _sipActiveCall,
        _sipSecondaryLeg,
        ringingFrontCallId
    ) { cellSnap, sipCall, sipSecondary, ringingFront ->
        // ES-PEI23 verdict liveness: compose always receives the live-verdict
        // SIP leg so a stale scam verdict can never surface (or survive a swap)
        // on the wrong call; answer/end/revocation clear it through the gate.
        val sipLive = sipCall?.let(::sipScamVerdictLive)
        val composed = UnifiedCallComposer.compose(
            cellSnap.primary, cellSnap.secondary, sipLive,
            ringingFrontCallId = ringingFront
        )
        // #59 fix-4: surface same-account second SIP leg via existing secondary channel when free.
        val withSecondary =
            if (sipSecondary != null && sipCall != null && composed.secondaryCall == null) {
                composed.copy(secondaryCall = UnifiedCallComposer.sipAsSecondary(sipSecondary))
            } else {
                composed
            }.withMergedLegProtection(sipSecondary)
        // Issue #59 Bug A: nothing ever set canMerge=true for SIP, so the
        // merge tile was unreachable. Publish it exactly when the planner
        // says MERGE_READY for the live primary/secondary pair AND the
        // engine reports a verified conference capability.
        if (sipCall != null && sipSecondary != null &&
            withSecondary.primaryCall?.callId == sipCall.callId &&
            engine?.canConference() == true &&
            mergeActionInStagedOrder() == MergeAction.SIP_MERGE_READY
        ) {
            withSecondary.copy(
                primaryCall = withSecondary.primaryCall?.copy(canMerge = true)
            )
        } else {
            withSecondary
        }
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = UnifiedCallState()
    )

    init {
        // #844: the ring decision reads both SIP legs and all SIM calls itself
        // (IncomingRingController.sync); these collectors only say that a leg
        // changed. The second leg can be the one the user talks on.
        incomingRing.setSource(RingTransport.SIP, ::sipRingCalls)
        scope.launch {
            _sipActiveCall.collect { call ->
                // Talking again: a later hold is a new one, with its own reason.
                if (call?.localHold == LocalHoldState.IDLE && call.callId == sipParkedByApp &&
                    pendingHolds.pendingFor(call.callId) == null
                ) {
                    sipParkedByApp = null
                }
                incomingRing.sync()
            }
        }
        scope.launch { _sipSecondaryLeg.collect { incomingRing.sync() } }
        // #845/#844: while the lab WAV engine's file mode is active
        // (Core.useFiles is process-global) it is the single ring owner. The
        // toggle follows the registry's engine-confirmed active marker, so
        // every labAudioEnd path (finishCall, shutdown, apply failure) clears
        // it - no second ring decision at the call site.
        scope.launch {
            LabAudioRegistry.active.collect { active ->
                incomingRing.setLabWavRingEngineActive(active != null)
            }
        }
        // #834 K19: the captions / WAV-tap switches apply to the LIVE call at
        // once. The first emission is only the value already in force at
        // startup, so it is dropped; every later change goes through one
        // function that gates the store, detaches/reattaches the engine tap
        // and toggles the native filter.
        scope.launch {
            settingsRepository.settings
                .map { it.captionsEnabled to it.transcriptTapEnabled }
                .distinctUntilChanged()
                .drop(1)
                .collect { applyCaptionsSettings() }
        }
        // #834: the answer to the slow-phone question counts for this call too.
        scope.launch {
            settingsRepository.settings
                .map { it.slowPhoneCaptions }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    slowPhoneCalls.onChoiceChanged()
                    slowPhoneCalls.callKeys.forEach(::applyCaptionPlan)
                }
        }
        // #56: actual audio-device sampling follows SIP call publication.
        // It starts when the first leg appears (the same _sipActiveCall /
        // _sipSecondaryLeg state that route reports update) and is released
        // when the last leg ends. Idempotent start/stop makes this safe
        // across secondary-leg promotion and duplicate emissions.
        scope.launch {
            combine(_sipActiveCall, _sipSecondaryLeg) { primary, secondary ->
                primary != null || secondary != null
            }.distinctUntilChanged().collect { inCall ->
                if (inCall) actualRouteProvider.start() else actualRouteProvider.stop()
            }
        }
        // #449: complete cross-transport swaps only after Telecom confirms the
        // cellular hold, and auto-resume a held leg when the other transport's
        // leg ends. Snapshot-driven so CellularCallManager needs no new hook.
        scope.launch {
            var lastHoldingSipId: String? = null
            var lastCellularPrimaryId: String? = null
            var lastCellularPhase: CallPhase? = null
            // #1230 D1: a Telecom re-push deferred while a SIM call was
            // answered/active flushes the moment no tracked SIM call is
            // answered/active anymore (reads tracked calls directly, so a
            // quiet answered call's end is seen too).
            var lastSimAnsweredActive = cellularCallManager.simCallAnsweredOrActive()
            cellularCallManager.snapshot.collect { snap ->
                val simAnsweredActive = cellularCallManager.simCallAnsweredOrActive()
                if (lastSimAnsweredActive && !simAnsweredActive) flushDeferredTelecomRepush()
                lastSimAnsweredActive = simAnsweredActive
                val cell = snap.primary
                val holdingSip = cellularCallHoldingSip(cell)
                val previousHoldingId = lastHoldingSipId
                lastHoldingSipId = holdingSip?.callId
                val previousId = lastCellularPrimaryId
                lastCellularPrimaryId = cell?.callId
                val previousPhase = lastCellularPhase
                // #844: the user parked the SIM call too, so nobody is being listened to.
                if (RingPolicy.userParkedSimCall(
                        previousId, lastCellularPhase, cell?.callId, cell?.phase, otherSimCall = snap.secondary != null
                    )
                ) {
                    sipParkedByApp = null
                }
                // #827: a SIM call answered outside the app (Bluetooth headset,
                // watch, system UI) shows up here as ringing -> ACTIVE for the
                // same call. Only now does SIP make way; the app's own answers
                // already parked it in answerCurrentOrById, and the planner
                // guard makes this second call a no-op in that case.
                val cellularAnswered = cell != null && cell.callId == previousId &&
                    isCellularAnswerTransition(lastCellularPhase, cell.phase)
                if (cellularAnswered) {
                    pauseActiveSipCallIfAny()
                }
                lastCellularPhase = cell?.phase
                // #462: observed cellular ON_HOLD confirms swap continuations
                // (resume SIP) and clears outgoing-SIP contingencies; a vanished
                // tracked leg clears without touching SIP (kept held).
                executeCrossTransportActions(
                    crossTransportHolds.onCellularSnapshot(cell?.callId, cell?.phase)
                )
                val sip = _sipActiveCall.value
                if (sip != null && UnifiedCallActionPlanner.CrossTransportSwapPolicy.resumeSipAfterCellularEnd(
                        cellularEnded = previousHoldingId != null && holdingSip == null,
                        sipIsOnHold = sip.isOnHold
                    )
                ) {
                    setSipHold(sip.callId, false)
                }
                // #1355: the SIM call that caused a parked Telecom hold ended
                // or was replaced without the park being applied. If the park is
                // still present the engine was never held (#827), so only clear
                // the park and tell Telecom ACTIVE again.
                val parked = parkedTelecomHold
                val parkedSimGone = parked != null &&
                    previousId != null &&
                    (previousPhase == CallPhase.INCOMING || previousPhase == CallPhase.RINGING) &&
                    (cell == null || cell.callId != previousId ||
                        (cell.phase != CallPhase.INCOMING && cell.phase != CallPhase.RINGING && cell.phase != CallPhase.ACTIVE)) &&
                    (parked.ringingSimCallId == null || parked.ringingSimCallId == previousId)
                if (parkedSimGone) {
                    resumeParkedTelecomHoldIfUnanswered(previousId)
                }
            }
        }
        // Strictly validate persisted line whenever SIMs or SIP accounts change.
        // Never silently jumps to another line if the selected line vanishes.
        scope.launch {
            availableLines.collect { lines ->
                val cfg = settingsRepository.current
                val rawSelected = cfg.selectedLineId
                val legacy = rawSelected as? CallLineId.LegacySim
                val migrated = legacy?.let { resolveLegacy(it, lines.sims.map { sim -> sim.id }) }
                if (legacy != null && migrated == null) {
                    // Ambiguous/missing legacy selection: leave the stored
                    // value intact; it stays unavailable for ordinary routing
                    // (fail-closed downstream) until a unique match exists or
                    // the user re-selects a line.
                } else {
                    val effective = migrated ?: rawSelected
                    if (migrated != null) {
                        settingsRepository.setSelectedLine(migrated, markAsUserChosen = false)
                    }
                    val validated = CallRouter.validateSelectedLine(
                        current = effective,
                        lines = lines,
                        hasEverSelectedLine = cfg.hasEverSelectedLine
                    )
                    if (validated != effective) {
                        settingsRepository.setSelectedLine(validated, markAsUserChosen = false)
                    }
                }
            }
        }
        // Issue #489 debug event stream (#624 HOLD rework: one app, one build -
        // collectors register in every variant; the runtime master switch,
        // OFF by default, silences every emission while off).
        scope.launch {
            _sipActiveCall.collect { current ->
                emitDebugCallSignals(EvenStevenCallSignal.LEG_PRIMARY, debugLastPrimaryCall, current)
                debugLastPrimaryCall = current
            }
        }
        scope.launch {
            _sipSecondaryLeg.collect { current ->
                emitDebugCallSignals(EvenStevenCallSignal.LEG_SECONDARY, debugLastSecondaryCall, current)
                debugLastSecondaryCall = current
            }
        }
        scope.launch {
            _activeEngineKind.collect { kind ->
                val previous = debugLastEngineKind
                debugLastEngineKind = kind
                val info = _sipActiveCall.value
                if (previous != kind && kind != null && info != null &&
                    EvenStevenEventStreamGate.enabled(settingsRepository.current.debugEventStreamEnabled)
                ) {
                    EvenStevenEvents.dispatcher.callState(
                        phase = info.phase.name,
                        changed = "engine",
                        engine = debugEngineToken(),
                        screen = debugScreen(EvenStevenCallSignal.LEG_PRIMARY),
                    )
                }
            }
        }
        // #489 T3: figures ticker + frame watchdog drive on the existing Main
        // scope, in every variant; toggle-gated per emission inside the stream
        // (runtime master switch, OFF by default) so nothing emits while off.
        evenStevenEventStream.bind(
            scope = scope,
            calls = _sipActiveCall,
            secondaryCalls = _sipSecondaryLeg,
            engineLabel = { _activeEngineKind.value?.name },
            snapshot = { callId -> getSipCallStats(callId) },
        )
    }

    fun consumeCallError() {
        _lastCallError.value = null
    }

    fun consumeLastCallFailure() {
        _lastCallFailure.value = null
    }

    /** The call behind the newest failure, paired with that failure (#833 "Call again"). */
    @Volatile
    private var failedCallTarget: Pair<CauseChain, FailedCallTarget>? = null

    /** True when [failure] is of a call placed with video (#833). */
    fun placedWithVideo(failure: CauseChain): Boolean =
        failedCallTarget?.takeIf { it.first === failure }?.second?.withVideo == true

    /** What the app knew when the newest failure happened, paired with that failure ("More info"). */
    @Volatile
    private var failedCallFacts: Pair<CauseChain, FailedCallFacts>? = null

    /** The app's own facts about [failure]; empty when there are none (#833 "More info"). */
    fun failedCallFactsOf(failure: CauseChain): FailedCallFacts =
        failedCallFacts?.takeIf { it.first === failure }?.second ?: FailedCallFacts()

    /** Must never stop the message itself: a fact that can't be read is left out. */
    private fun failedCallFactsFor(line: CallLineId?): FailedCallFacts {
        val account = (line as? CallLineId.Sip)?.let { sipAccountRepository.getAccount(it.accountId) }
        return FailedCallFacts(
            line = runCatching { labelForLine(line) }.getOrNull()?.takeIf { it.isNotBlank() },
            server = account?.let { "${it.domain}:${it.port}" },
            connection = when {
                account != null -> listOfNotNull(internetTypeNow(appContext), account.transport.label).joinToString(" · ")
                // Without the SIM's own id it would be a guess about the other SIM.
                line != null -> runCatching {
                    simRepository.refreshSims().bindings.firstOrNull { it.descriptor.id == line }?.subscriptionId
                }.getOrNull()?.let { mobileNetworkTypeNow(appContext, it) }
                else -> null
            },
        )
    }

    /** The call to repeat for [failure], or null when "Call again" must not be offered (#833). */
    fun callAgainTarget(failure: CauseChain): FailedCallTarget? =
        failedCallTarget?.takeIf { it.first === failure }?.second
            ?.takeIf { offersCallAgain(failure, it.withVideo) }

    /** Number and line of the tracked SIP call [callId]; null for a conference. */
    fun failedSipCallTarget(callId: String): FailedCallTarget? = sipCallById(callId)?.let(::failedCallTargetOf)

    private fun failedCallTargetOf(info: UnifiedCallInfo): FailedCallTarget? =
        if (info.isConference) null
        else FailedCallTarget.of(info.remoteNumber, info.lineId, info.remoteName, info.isVideoCall)

    /** Every ended call may report here; only a failure reaches the slot (#833). */
    fun reportCallFailure(chain: CauseChain, target: FailedCallTarget? = null) {
        // Set first, so the message never shows before its own target is known.
        if (isFailureClass(chain)) {
            failedCallTarget = target?.let { chain to it }
            failedCallFacts = chain to failedCallFactsFor(target?.lineId)
        }
        _lastCallFailure.update { pending -> pendingFailureAfter(pending, chain) }
    }

    /**
     * Surfaces a refused placement through the shared inline notice state, for
     * callers that must stop before [placeCall] — e.g. CallIntentActivity's
     * non-Exact explicit-handle gate. Formatting reuses [formatRouteError],
     * so the existing route_err_* strings apply unchanged. No modal dialog.
     */
    fun reportCallError(error: RouteError) {
        _lastCallError.value = StrictErrorState(message = formatRouteError(error))
    }

    /**
     * Builds an immediate, synchronous snapshot of live SIMs, SIP accounts, and SIP statuses.
     * Prevents any coroutine dispatch lag from `combine(...).stateIn(...)` during strict placement.
     */
    fun currentLinesSnapshot(): AvailableLinesSnapshot = linesFor(simRepository.inventory.value)

    private fun linesFor(inventory: SimInventory): AvailableLinesSnapshot =
        UnifiedCallComposer.buildAvailableLines(
            sims = inventory.lines,
            accounts = sipAccountRepository.accounts.value,
            statuses = _accountStatuses.value
        )

    fun resolveListTap(source: TapSource): ListTapDecision {
        val inventory = simRepository.refreshSims()
        val cfg = settingsRepository.current
        // Parse-only legacy pins (favorites DB / recents) are substituted here,
        // at use, only on a unique full-identity match; the stored legacy key
        // is not rewritten. Unresolved legacy values flow through unchanged
        // and fail closed to AskUser in the router below.
        val legacyCandidates = inventory.lines.map { it.id }
        val resolvedSource: TapSource = when (source) {
            is TapSource.Recent -> (source.lastLineId as? CallLineId.LegacySim)
                ?.let { legacy -> resolveLegacy(legacy, legacyCandidates) }
                ?.let { resolved -> source.copy(lastLineId = resolved) } ?: source
            is TapSource.Favorite -> (source.pinnedLineId as? CallLineId.LegacySim)
                ?.let { legacy -> resolveLegacy(legacy, legacyCandidates) }
                ?.let { resolved -> source.copy(pinnedLineId = resolved) } ?: source
            is TapSource.Contact -> source
        }
        return CallRouter.resolveListTap(
            source = resolvedSource,
            currentSelectedLine = cfg.selectedLineId,
            lines = currentLinesSnapshot(),
            policy = cfg.routingPolicy,
            emergencyDetector = emergencyDetector
        )
    }

    /** Clears the last emergency fallback (the UI calls this after showing it). */
    fun consumeEmergencyFallback() {
        _emergencyFallback.value = null
    }

    private fun publishEmergencyFallback(number: String, reason: String, triedLabel: String?) {
        _emergencyFallback.value = EmergencyFallbackUi(
            number = number,
            reason = reason,
            triedPickedLineLabel = triedLabel
        )
        // One dialog surface from every entry point. If the launch is refused
        // (activity-start restrictions), the inline call notice already set by
        // the placement path remains visible as the fallback surface.
        runCatching {
            appContext.startActivity(
                Intent(appContext, org.evensteven.phone.ui.EmergencyFallbackActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            )
        }
    }

    private fun labelForLine(line: CallLineId?): String? = when (line) {
        is CallLineId.Sip -> sipAccountRepository.getAccount(line.accountId)?.effectiveLabel
        is CallLineId.Sim, is CallLineId.LegacySim ->
            linesFor(simRepository.refreshSims()).labelFor(line)
        null -> null
    }

    private fun hasUsableCellular(lines: AvailableLinesSnapshot): Boolean =
        lines.sims.any {
            it.serviceState == SimServiceState.IN_SERVICE ||
                it.serviceState == SimServiceState.UNKNOWN
        }

    /**
     * Strict fail-closed call placement entry point.
     * Routes exclusively via CallRouter and executes ONLY the exact approved RouteDecision.
     * Emergency dials get one automatic retry on the configured fail line; a
     * still-blocked result is published on [emergencyFallback].
     */
    fun placeCall(
        rawNumber: String,
        requestedLine: CallLineId?,
        displayName: String = rawNumber,
        withVideo: Boolean = false
    ): CallPlacementResult = placeCallWithEmergencyRetry(
        rawNumber = rawNumber,
        requestedLine = requestedLine,
        displayName = displayName,
        withVideo = withVideo,
        isEmergencyRetry = false,
        triedLabel = null
    )

    private fun placeCallWithEmergencyRetry(
        rawNumber: String,
        requestedLine: CallLineId?,
        displayName: String,
        withVideo: Boolean,
        isEmergencyRetry: Boolean,
        triedLabel: String?
    ): CallPlacementResult {
        val result = placeCallInternal(
            rawNumber = rawNumber,
            requestedLine = requestedLine,
            displayName = displayName,
            withVideo = withVideo,
            isEmergencyRetry = isEmergencyRetry
        )
        if (result !is CallPlacementResult.Blocked) return result

        val candidate = CallRouter.extractEmergencyCandidate(rawNumber)
        if (candidate.isEmpty() || !emergencyDetector.isEmergencyNumber(candidate)) return result
        // Remote refusal is first inside [placeCallInternal]; this guard keeps
        // a remote refusal from retrying or showing a fallback dialog.
        if (LabControl.isLabDispatch()) return result
        if (isEmergencyRetry) {
            publishEmergencyFallback(candidate, result.message, triedLabel)
            return result
        }

        val failLine = settingsRepository.current.emergencyLineFailLine
        val retryLine = emergencyRetryLine(
            isEmergency = true,
            remoteOriginated = false,
            attemptedLineId = result.attemptedLineId,
            failLine = failLine,
            alreadyRetried = false
        )
        if (retryLine != null) {
            return placeCallWithEmergencyRetry(
                rawNumber = rawNumber,
                requestedLine = retryLine,
                displayName = displayName,
                withVideo = withVideo,
                isEmergencyRetry = true,
                triedLabel = labelForLine(retryLine)
            )
        }
        publishEmergencyFallback(candidate, result.message, null)
        return result
    }

    private fun placeCallInternal(
        rawNumber: String,
        requestedLine: CallLineId?,
        displayName: String,
        withVideo: Boolean,
        isEmergencyRetry: Boolean = false
    ): CallPlacementResult {
        // #489 P5: API-originated dials of emergency numbers are refused. The
        // dispatcher cannot always recover the number from the tapped node, so
        // the guard lives here, keyed on dispatch origin. Touch-originated
        // dials (context false) keep the existing emergency routing below.
        if (shouldRefuseLabEmergency(
                number = rawNumber,
                labOriginated = LabControl.isLabDispatch(),
                isEmergency = { emergencyDetector.isEmergencyNumber(it) }
            )
        ) {
            // Category-only log: never log the dialed number.
            onSipLog("lab emergency dial refused")
            val msg = LabControl.labEmergencyMessage(appContext)
            _lastCallError.value = StrictErrorState(message = msg)
            return CallPlacementResult.Blocked(msg)
        }
        if (isEmergencyRetry) {
            onSipLog("emergency retry on line=${requestedLine?.storageKey}")
        }
        // Any line counts, a PBX included: its emergency centre calls back too.
        if (CallRouter.reachesEmergencyNumber(rawNumber) { emergencyDetector.isEmergencyNumber(it) }) {
            settingsRepository.noteEmergencyCall()
        }

        // Prevent accidental rapid double-tap duplicate calls within 800ms
        val now = System.currentTimeMillis()
        val dedupeKey = CallPlacementGuard.dedupeKey(rawNumber, requestedLine?.storageKey, withVideo)
        if (CallPlacementGuard.isDuplicate(dedupeKey, lastPlacedKey, lastPlacedAtMs, now)) {
            return CallPlacementResult.Placed
        }

        val inventory = simRepository.refreshSims()
        val lines = linesFor(inventory)
        val policy = settingsRepository.current.routingPolicy
        val emergencyCandidate = CallRouter.extractEmergencyCandidate(rawNumber)
        val isEmergency = emergencyCandidate.isNotEmpty() &&
            emergencyDetector.isEmergencyNumber(emergencyCandidate)
        // The line the fail-closed surface reports as attempted when routing
        // rejects an emergency dial: with no usable cellular line and a
        // configured emergency line, that is the effective line; otherwise the
        // requested line is what was actually attempted.
        val effectiveLine: CallLineId? =
            if (isEmergency && !isEmergencyRetry && policy.emergencyNoSimLine != null && !hasUsableCellular(lines)) {
                policy.emergencyNoSimLine
            } else {
                requestedLine
            }

        return when (
            val result = CallRouter.route(
                rawNumber = rawNumber,
                requestedLine = requestedLine,
                lines = lines,
                policy = policy,
                emergencyDetector = emergencyDetector,
                isEmergencyRetry = isEmergencyRetry
            )
        ) {
            is RouteResult.Rejected -> {
                val msg = formatRouteError(result.error)
                onSipLog("STRICT ROUTE BLOCKED")
                _lastCallError.value = StrictErrorState(message = msg)
                (result.error as? RouteError.SipAccountNotOnline)?.let {
                    recordLineNotOnline(it, rawNumber, displayName, effectiveLine)
                }
                CallPlacementResult.Blocked(
                    msg,
                    lineOffline = result.error is RouteError.SipAccountNotOnline,
                    attemptedLineId = effectiveLine
                )
            }

            is RouteResult.Proceed -> {
                val placedResult = executeDecision(result.decision, inventory, displayName, withVideo)
                if (placedResult is CallPlacementResult.Placed) {
                    lastPlacedKey = dedupeKey
                    lastPlacedAtMs = System.currentTimeMillis()
                }
                placedResult
            }
        }
    }

    /**
     * #833: a dial refused because the SIP line is not registered never sends
     * an INVITE, so no call-end path runs. Save the FAILED row here, with the
     * same line state the dialog shows. There is no SIP status to report.
     */
    private fun recordLineNotOnline(
        error: RouteError.SipAccountNotOnline,
        rawNumber: String,
        displayName: String,
        requestedLine: CallLineId?
    ) {
        val now = System.currentTimeMillis()
        val fields = org.evensteven.phone.model.CallFailureFields(
            telecomCode = android.telecom.DisconnectCause.ERROR,
            sipPhrase = SipCallTransitions.boundedSipText(lineStateText(error)),
            endedAtMs = now,
            neverConnected = true
        )
        callLogRepository.addSipCallRecord(
            remoteNumber = rawNumber,
            remoteName = displayName.ifBlank { rawNumber },
            accountId = (requestedLine as? CallLineId.Sip)?.accountId.orEmpty(),
            accountLabel = error.accountLabel,
            direction = CallDirection.FAILED,
            timestampMs = now,
            durationSec = 0L,
            causeJson = failureSnapshotJson(
                fields,
                org.evensteven.phone.model.CallFailureDisplay.verbatimRowText(fields, CallTransportType.SIP)
            )
        )
    }

    @SuppressLint("MissingPermission")
    private fun executeDecision(
        decision: RouteDecision,
        inventory: SimInventory,
        displayName: String,
        withVideo: Boolean = false
    ): CallPlacementResult {
        return when (decision) {
            is RouteDecision.PlaceCellularCall -> {
                if (!decision.isEmergency &&
                    ContextCompat.checkSelfPermission(appContext, Manifest.permission.CALL_PHONE)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    val msg = appContext.getString(R.string.route_err_sim_permission)
                    _lastCallError.value = StrictErrorState(message = msg)
                    return CallPlacementResult.Blocked(msg, attemptedLineId = decision.sim.id)
                }

                val handle = if (decision.isEmergency) {
                    simRepository.findHandle(decision.sim.id)
                } else {
                    simRepository.revalidateHandle(inventory, decision.sim.id)
                }
                if (handle == null) {
                    val msg = appContext.getString(R.string.route_err_sim_unavailable, decision.sim.effectiveLabel)
                    _lastCallError.value = StrictErrorState(message = msg)
                    return CallPlacementResult.Blocked(msg, attemptedLineId = decision.sim.id)
                }

                leaveQuietSipCallToDial()
                // #449/#462: never dial cellular over an unconfirmed-held SIP
                // leg. Emergency dialing is exempt (never delay an emergency
                // on a hold). The dial is contingent on the SIP hold: register
                // BEFORE issuing it so both confirmation paths (async signal
                // and reentrant ConfirmedWhileInFlight) and the inbound expiry
                // (resolveHoldExpiry) are scoped to this dial; on expiry the
                // placed cellular leg rolls back instead of overlapping SIP.
                val sipToHold = _sipActiveCall.value
                var cellularDialToken: Long? = null
                if (!decision.isEmergency && sipToHold != null &&
                    (!sipToHold.isOnHold || sipToHold.holdPending)
                ) {
                    val token = crossTransportHolds.register(
                        kind = CrossTransportHoldTracker.Kind.SIP_HOLD_FOR_CELLULAR_DIAL,
                        sipCallId = sipToHold.callId,
                        cellularCallId = null,
                        baselineCellularCallId = cellularCallManager.snapshot.value.primary?.callId
                    )
                    scheduleCrossTransportTimeout(token)
                    cellularDialToken = token
                    val accepted = sipToHold.holdPending || setSipHold(sipToHold.callId, true)
                    if (!accepted) {
                        crossTransportHolds.cancel(token)
                        val msg = appContext.getString(R.string.route_err_sip_busy)
                        _lastCallError.value = StrictErrorState(message = msg)
                        return CallPlacementResult.Blocked(msg, attemptedLineId = decision.sim.id)
                    }
                }

                val placed = runCatching {
                    val uri = Uri.fromParts("tel", decision.number, null)
                    val extras = Bundle().apply {
                        putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
                    }
                    val hook = cellularPlacementHookForTest
                    if (hook != null) hook(handle, uri, extras) else telecomManager.placeCall(uri, extras)
                }.isSuccess

                if (placed) {
                    CallPlacementResult.Placed
                } else {
                    // Dial never placed: no contingency to roll back.
                    cellularDialToken?.let { crossTransportHolds.cancel(it) }
                    val msg = appContext.getString(R.string.route_err_cellular_failed)
                    _lastCallError.value = StrictErrorState(message = msg)
                    CallPlacementResult.Blocked(msg, attemptedLineId = decision.sim.id)
                }
            }

            is RouteDecision.PlaceEmergencyCellular -> {
                leaveQuietSipCallToDial()
                val placed = runCatching {
                    val uri = Uri.fromParts("tel", decision.number, null)
                    val extras = Bundle()
                    decision.preferredSim?.let { sim ->
                        simRepository.findHandle(sim.id)?.let { handle ->
                            extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
                        }
                    }
                    telecomManager.placeCall(uri, extras)
                }.isSuccess

                if (placed) {
                    CallPlacementResult.Placed
                } else {
                    val msg = appContext.getString(R.string.route_err_cellular_failed)
                    _lastCallError.value = StrictErrorState(message = msg)
                    CallPlacementResult.Blocked(msg, attemptedLineId = decision.preferredSim?.id)
                }
            }

            is RouteDecision.PlaceSipCall -> {
                // A call that rings unheard never makes the line busy for the user.
                val activeSip = _sipActiveCall.value?.takeUnless { it.ringsQuietly }
                val secondarySip = _sipSecondaryLeg.value
                val stageSecondLeg = if (activeSip != null && secondarySip == null && !pendingSipOutgoing.isBusy()) {
                    // #59 fix-4: relax ONLY the outgoing-second-leg gate when planMerge allows staging.
                    val primaryDesc = sipMergeDescriptor(activeSip)
                    val account = sipAccountRepository.getAccount(decision.accountId)
                    val candidateDesc = MergeLegDescriptor(
                        transport = CallTransportType.SIP,
                        phase = CallPhase.CONNECTING,
                        accountId = decision.accountId,
                        requiredEncryption = account?.mediaEncryption,
                        holdable = false
                    )
                    UnifiedCallActionPlanner.planMerge(primaryDesc, candidateDesc) == MergeAction.SIP_STAGE
                } else {
                    false
                }
                if ((activeSip != null && !stageSecondLeg) || pendingSipOutgoing.isBusy() || secondarySip != null) {
                    val msg = appContext.getString(R.string.route_err_sip_busy)
                    _lastCallError.value = StrictErrorState(message = msg)
                    return CallPlacementResult.Blocked(msg, attemptedLineId = CallLineId.Sip(decision.accountId))
                }
                leaveQuietSipCallToDial()
                if (stageSecondLeg) {
                    // Hold first leg via existing path; refuse staging if hold is not accepted.
                    val held = setSipHold(activeSip!!.callId, true)
                    if (held) mergeStagedPrimaryCallId = activeSip!!.callId // #59 staging marker
                    if (!held) {
                        val msg = appContext.getString(R.string.route_err_sip_busy)
                        _lastCallError.value = StrictErrorState(message = msg)
                        return CallPlacementResult.Blocked(msg, attemptedLineId = CallLineId.Sip(decision.accountId))
                    }
                }

                SipForegroundService.start(appContext)
                // #449/#462: hold a live cellular leg before the SIP leg goes
                // out. Telecom hold is async, so the request is contingent:
                // register BEFORE toggling; the snapshot collector clears the
                // contingency when Telecom reports ON_HOLD, and the timeout
                // cancels this SIP dial (restoring the cellular baseline) when
                // confirmation never arrives — mirroring PendingHoldRequests.
                // Emergency-like PBX dials are exempt from the contingency
                // (never delay/cancel an emergency dial on a hold, mirroring
                // the outgoing-cellular exemption above); the toggle request
                // is still issued best-effort.
                val cellToHold = cellularCallToHold(cellularCallManager.snapshot.value.primary)
                var outgoingSipHoldToken: Long? = null
                if (cellToHold != null) {
                    if (!decision.bypassTelecomForEmergency) {
                        val token = crossTransportHolds.register(
                            kind = CrossTransportHoldTracker.Kind.CELLULAR_HOLD_FOR_SIP_DIAL,
                            sipCallId = null,
                            cellularCallId = cellToHold.callId,
                            baselineSipCallId = _sipActiveCall.value?.callId
                        )
                        scheduleCrossTransportTimeout(token)
                        outgoingSipHoldToken = token
                    }
                    cellularCallManager.toggleHold()
                }
                val effectiveDisplayName = displayName.ifBlank { decision.target }

                // CRITICAL: When dialing an emergency-like PBX number (e.g. 112/911) with
                // forceEmergencyViaSim == false, bypass TelecomManager.placeCall() completely
                // so Android/OEM firmware can NEVER hijack it into real cellular emergency services.
                if (decision.bypassTelecomForEmergency) {
                    onSipLog("Local PBX mode: direct SIP INVITE (Telecom bypassed)")
                    val started = initiateSipOutgoing(
                        conn = null,
                        number = decision.target,
                        accountId = decision.accountId,
                        displayName = effectiveDisplayName,
                        withVideo = withVideo,
                        asSecondaryLeg = stageSecondLeg
                    )
                    return if (started) {
                        CallPlacementResult.Placed
                    } else {
                        cancelOutgoingSipHoldContingency(outgoingSipHoldToken)
                        if (stageSecondLeg) {
                            // Staging failed before second leg became active; best-effort resume primary.
                            onSipLog("sip_merge_stage_failed reason=second_leg_start")
                            mergeStagedPrimaryCallId = null
                            val primaryId = activeSip?.callId
                            if (primaryId != null) runCatching { setSipHold(primaryId, false) }
                        }
                        val msg = appContext.getString(R.string.route_err_sip_engine)
                        _lastCallError.value = StrictErrorState(message = msg)
                        CallPlacementResult.Blocked(msg, attemptedLineId = CallLineId.Sip(decision.accountId))
                    }
                }

                val requestId = pendingSipOutgoing.register(
                    SipDialRequest(decision.target, decision.accountId, effectiveDisplayName, withVideo, stageSecondLeg)
                )
                if (requestId == null) {
                    cancelOutgoingSipHoldContingency(outgoingSipHoldToken)
                    val msg = appContext.getString(R.string.route_err_sip_busy)
                    _lastCallError.value = StrictErrorState(message = msg)
                    return CallPlacementResult.Blocked(msg, attemptedLineId = CallLineId.Sip(decision.accountId))
                }

                if (!sipTelecomHelper.placeOutgoingSipCall(requestId, decision.target)) {
                    val pending = pendingSipOutgoing.take(requestId)
                    val started = pending != null && startPendingSipCall(pending, null)
                    if (!started) {
                        cancelOutgoingSipHoldContingency(outgoingSipHoldToken)
                        if (stageSecondLeg) {
                            onSipLog("sip_merge_stage_failed reason=second_leg_start")
                        }
                        val msg = appContext.getString(R.string.route_err_sip_engine)
                        _lastCallError.value = StrictErrorState(message = msg)
                        return CallPlacementResult.Blocked(msg, attemptedLineId = CallLineId.Sip(decision.accountId))
                    }
                }
                CallPlacementResult.Placed
            }
        }
    }

    fun formatRouteError(error: RouteError): String = when (error) {
        RouteError.EmptyNumber -> appContext.getString(R.string.route_err_empty_number)
        RouteError.NoLineSelected -> appContext.getString(R.string.route_err_no_line)
        is RouteError.InvalidNumberForSim ->
            appContext.getString(R.string.route_err_invalid_number_for_sim, error.number)
        is RouteError.SimUnavailable ->
            appContext.getString(R.string.route_err_sim_unavailable, error.requestedHandleId)
        is RouteError.SipAccountNotFound ->
            appContext.getString(R.string.route_err_sip_missing)
        is RouteError.SipAccountDisabled ->
            appContext.getString(R.string.route_err_sip_disabled, error.accountLabel)
        is RouteError.SipAccountNotOnline ->
            appContext.getString(R.string.route_err_sip_offline, error.accountLabel, lineStateText(error))
        is RouteError.InvalidSipTarget ->
            appContext.getString(R.string.route_err_invalid_sip_target, error.input)
    }

    /** Registration state of a line that is not online, plus the reported detail. */
    private fun lineStateText(error: RouteError.SipAccountNotOnline): String {
        val stateLabel = appContext.getString(registrationStateLabelRes(error.state.labelKey))
        // #625: a date-shaped failure detail renders the localized
        // clock-skew hint with the underlying short error instead of the
        // bare TLS error (CertDateClockSkew KDoc carries the rationale).
        return stateLabel + CertDateClockSkew.clockSkewDetailSuffix(
            error.detail,
            appContext.getString(R.string.cert_date_wrong)
        )
    }

    // ---------------------------------------------------------------- Unified In-Call Actions

    fun answerCurrentOrById(
        callId: String? = null,
        transportHint: CallTransportType? = null,
        withVideo: Boolean = false
    ) {
        val targetTransport = resolveTransport(callId, transportHint) ?: return
        when (targetTransport) {
            CallTransportType.CELLULAR -> {
                // #1178 answering is exactly the call-state change whose Telecom
                // mute re-deliveries must stay artefacts: drop any stale
                // genuine-unmute transition before the cellular answer dispatch
                // (covers every app-side answer funnel: in-call UI buttons,
                // notification/lock-screen ACTION_ANSWER intents through
                // CallActionReceiver/InCallActivity, automation).
                telecomUnmuteOrigin = null
                markTelecomMuteArtefactEvent()
                // #1178-cell answer-cooldown: Telecom's answer-time mute(false)
                // policy flip fires synchronously inside this dispatch, AFTER
                // the clear above, and its service-wide true->false echo would
                // re-arm the marker before the artefact re-deliveries consume
                // it. Arm the cooldown so the flip's echo cannot bless the
                // artefact (see onInCallServiceUnmuteEcho); the window settles
                // on the answer's first primary-leg re-delivery.
                AnswerFlipCooldown.arm()
                // #827: answering is the moment SIP goes on hold. While the SIM
                // call only rang, SIP stayed live; parking it here (before the
                // cellular answer dispatch) keeps one live call at a time on
                // the audio path. No-op when no SIP call is active or it is
                // already held.
                pauseActiveSipCallIfAny()
                cellularCallManager.answer(callId)
            }
            CallTransportType.SIP -> {
                val id = callId ?: _sipActiveCall.value?.callId ?: _sipSecondaryLeg.value?.callId ?: return
                answerSipCall(id, withVideo = withVideo)
            }
        }
    }

    /**
     * #1230 platform funnel: a SIM call transitioned ringing -> answered,
     * whoever answered it — call key, headset/car button, watch, another app
     * through Telecom, auto-answer. Telecom's answer-time mute(false) policy
     * flip runs for every answerer, not only the app's own Answer button
     * (AOSP Telecomm CallAudioManager.onIncomingCallAnswered: "Turn off mute
     * when a new incoming call is answered iff it's not a handover." ->
     * mute(false /* shouldMute */); the #1207 guard description: the flip
     * fires "inside the answer dispatch (ActionAnswerCall fires
     * onIncomingCallAnswered -> CallAudioManager.mute(false) before
     * Connection.onAnswer)"). An answer from outside never passes the app's
     * Answer funnel ([answerCurrentOrById] CELLULAR branch), so the guard must
     * arm here too, on the platform call-state transition every answerer
     * produces, mirroring the app-funnel entry order exactly (rc-actions
     * option B, verdict 00:24Z): clear the genuine-unmute origin stamp
     * (capturing its raced flip blessing first), stamp the artefact event,
     * arm the #1207 cooldown when not already open, then guardedly re-assert
     * the user's mute on the muted SIP primary (InCallService.setMuted docs:
     * "Sets the microphone mute state. When this request is honored, there will
     * be change to the `getCallAudioState()`"; state = "true if the
     * microphone should be muted; false otherwise"). While a SIM call is
     * answered/active the push would mute the answered SIM leg service-wide
     * (#1230 D1, the same channel rc-actions rejected as option C), so the pure
     * seam ([SipCallTransitions.decideMuteReassert]) decides per armed leg:
     * local re-assert through applySipMute(true) for the primary leg (info
     * publish + engine.setMute, Telecom's re-push deferred until the SIM call
     * ends), never a push while the gate is closed; the push itself returns
     * only when no SIM call is answered/active. Arms consumed by the guarded
     * re-assert: the call muted right now, the raced flip blessing, the
     * muted-at-SIM-ring snapshot ([simRingMutedSipCallIds]) and the
     * muted-since-ring latch ([mutedSinceRingSipCallIds]); a genuine unmute
     * that landed well before the answer ([sipLastUnmuteApplyAtMs], outside
     * the answer window) wins over every arm.
     */
    fun onSimCallAnsweredTransition() {
        // #1230 path 2 (two-leg promotion): evaluate arms per live SIP leg, not
        // only the current front slot. Promotion (maybePromoteSecondary) can
        // move the ring-time-muted leg to the secondary slot between the
        // snapshot and the answer; a front-only read then misses its arm, and
        // the stamp-blessed delivery to the promoted front consumes the flip
        // blessing with no re-assert. Snapshot/latch/stamp all key by callId,
        // so each live leg is judged on its own arms below.
        val legs = listOfNotNull(_sipActiveCall.value, _sipSecondaryLeg.value)
            .filter { it.phase != CallPhase.ENDED && it.phase != CallPhase.DISCONNECTING &&
                it.phase != CallPhase.IDLE }
            .distinctBy { it.callId }
        if (legs.isEmpty()) {
            // No live SIP call: an ended/idle primary clears the arms (this
            // answer can never re-assert it); no SIP call at all keeps them
            // until the SIM ring ends without an answer clears them.
            if (_sipActiveCall.value != null) clearSimRingMuteArms()
            return
        }
        // The platform flip's service-wide true->false echo may have raced ahead
        // of this transition callback and blessed the genuine-unmute origin
        // stamp: capture it before the clear so the guarded re-assert below
        // still fires (#1178-cand2 per-leg scoping: only a stamp naming this
        // very leg inside the window is the answer flip's blessing).
        val origin = telecomUnmuteOrigin
        val now = SystemClock.elapsedRealtime()
        // #1230 rc-actions option B (verdict 00:24Z): mirror the app-funnel
        // answer-entry guard order exactly — clear the genuine-unmute origin
        // stamp, stamp the artefact event, arm the #1207 cooldown when not
        // already open. Consumers unchanged.
        telecomUnmuteOrigin = null
        markTelecomMuteArtefactEvent()
        if (!AnswerFlipCooldown.open(now)) AnswerFlipCooldown.arm()
        val snapshot = simRingMutedSipCallIds
        val latch = mutedSinceRingSipCallIds
        simRingMutedSipCallIds = emptySet()
        mutedSinceRingSipCallIds = emptySet()
        val primaryCallId = _sipActiveCall.value?.callId
        var localReassertDone = false
        for (leg in legs) {
            if (sipConnections[leg.callId] == null) continue
            val flipBlessed = origin != null &&
                origin.callId == leg.callId &&
                now - origin.atMs < AnswerFlipCooldown.WINDOW_MS
            // A genuine user unmute that landed well before this answer (outside
            // the answer window) must win for that leg: do not re-mute a call
            // the user unmuted on purpose. Inside the window a racing unmute
            // is dropped fail-safe (#1207 semantics; the user re-toggles).
            val userUnmutedLongBefore =
                !leg.isMuted && !flipBlessed &&
                    sipLastUnmuteApplyAtMs[leg.callId]?.let { now - it > AnswerFlipCooldown.WINDOW_MS } == true
            // Guarded re-assert arms, scoped to this leg's own arms keyed by
            // callId (snapshot/latch/stamp) or its live mute state.
            val armed = SipCallTransitions.muteReassertArmed(
                isMuted = leg.isMuted,
                flipBlessed = flipBlessed,
                everUnmuted = leg.callId in sipLastUnmuteApplyAtMs,
                mutedDuringSimRing = leg.callId in snapshot || leg.callId in latch
            )
            if (!armed || userUnmutedLongBefore) continue
            // #1230 D1: while a SIM call is answered/active the re-assert push
            // is service-wide through the bound InCallService and would mute
            // the answered SIM leg; the pure seam decides local apply vs
            // deferred Telecom re-push vs the push itself (gate open only when
            // no SIM call is answered/active).
            val action = SipCallTransitions.decideMuteReassert(
                legIsPrimary = leg.callId == primaryCallId,
                armed = true,
                userUnmutedLongBefore = false,
                simCallActive = cellularCallManager.simCallAnsweredOrActive()
            )
            when (action) {
                SipCallTransitions.MuteReassertAction.TELECOM_PUSH ->
                    sipConnections[leg.callId]?.setMuted(true)
                SipCallTransitions.MuteReassertAction.LOCAL_APPLY -> {
                    // Local re-assert: applySipMute(true) publishes the muted
                    // front leg and re-drives engine.setMute (engine-global mic
                    // truth covers every live leg); it must not fake Telecom's
                    // ack (telecomAckedMuted unchanged on this path). Telecom's
                    // own re-push is deferred until the SIM call ends.
                    if (!localReassertDone) {
                        applySipMute(true)
                        localReassertDone = true
                    }
                    deferTelecomRepush()
                }
                SipCallTransitions.MuteReassertAction.NONE -> {
                    // Secondary-armed leg while the gate is closed: no per-leg
                    // push may fire here (it would mute front+SIM service-wide,
                    // #1230 D2), the leg rides the primary's engine-global local
                    // apply when one fires, and its slot copy follows front
                    // toggles via applySipMute's sync (#1230 D2). Telecom's
                    // re-push for this armed leg is deferred with the primary's
                    // until the SIM call ends.
                    deferTelecomRepush()
                }
            }
        }
    }

    fun declineCurrentOrById(callId: String? = null, transportHint: CallTransportType? = null) {
        val targetTransport = resolveTransport(callId, transportHint) ?: return
        when (targetTransport) {
            CallTransportType.CELLULAR -> cellularCallManager.decline(callId)
            CallTransportType.SIP -> {
                val id = callId ?: _sipActiveCall.value?.callId ?: _sipSecondaryLeg.value?.callId ?: return
                declineSipCall(id)
            }
        }
    }

    fun hangupCurrentOrById(callId: String? = null, transportHint: CallTransportType? = null) {
        val targetTransport = resolveTransport(callId, transportHint) ?: return
        when (targetTransport) {
            CallTransportType.CELLULAR -> cellularCallManager.hangup(callId)
            CallTransportType.SIP -> {
                val id = callId ?: _sipActiveCall.value?.callId ?: _sipSecondaryLeg.value?.callId ?: return
                // Issue #59: hanging up a conference primary releases every
                // live leg, not just the primary's own dialog.
                val primary = _sipActiveCall.value
                if (primary != null && primary.isConference && primary.callId == id) {
                    primary.conferenceLegs.filter { !it.ended }.forEach { hangupSipCall(it.callId) }
                } else {
                    hangupSipCall(id)
                }
            }
        }
    }

    fun toggleMute() {
        val primary = callState.value.primaryCall ?: return
        when (primary.transportType) {
            CallTransportType.CELLULAR -> {
                // #1178-cand2 per-leg origin: a cellular toggle unmutes a
                // different leg — its honored echo must never bless a SIP
                // delivery. Clear any stale stamp at entry (preferred clear
                // site) and mark the push so the echo stamps non-matching.
                telecomUnmuteOrigin = null
                cellularUnmutePushArmed = true
                cellularCallManager.toggleMute()
            }
            CallTransportType.SIP -> toggleSipMute()
        }
    }

    fun toggleHold() {
        val primary = callState.value.primaryCall ?: return
        when (primary.transportType) {
            CallTransportType.CELLULAR -> cellularCallManager.toggleHold()
            CallTransportType.SIP -> {
                // While pending, a toggle joins the request instead of reading the
                // not-yet-published display state.
                val pending = pendingHolds.pendingFor(primary.callId)
                val target = if (pending != null) !pending.targetHold else !primary.isOnHold
                setSipHold(primary.callId, target)
            }
        }
    }

    fun swapCalls() {
        val state = callState.value
        val primary = state.primaryCall ?: return
        val secondary = state.secondaryCall ?: return
        when (UnifiedCallActionPlanner.planSwap(
            primary.transportType, secondary.transportType, secondary.phase, primary.phase
        )) {
            UnifiedCallActionPlanner.SwapAction.CELLULAR_SWAP -> cellularCallManager.swapCalls()
            UnifiedCallActionPlanner.SwapAction.CELLULAR_HOLD_SIP_UNHOLD -> {
                // #449/#462: hold cellular first; resume SIP only once Telecom reports
                // the cellular leg ON_HOLD (snapshot collector completes it, or
                // the contingency times out and SIP simply stays held).
                when (UnifiedCallActionPlanner.CrossTransportSwapPolicy.cellularPrimaryStep(
                    cellularCallManager.snapshot.value.primary?.phase
                )) {
                    UnifiedCallActionPlanner.CrossTransportSwapPolicy.Step.RESUME_SIP ->
                        setSipHold(secondary.callId, false)
                    UnifiedCallActionPlanner.CrossTransportSwapPolicy.Step.WAIT_CELLULAR_HOLD -> {
                        val cellId = cellularCallManager.snapshot.value.primary?.callId
                        if (cellId != null) {
                            val token = crossTransportHolds.register(
                                kind = CrossTransportHoldTracker.Kind.CELLULAR_HOLD_THEN_SIP_RESUME,
                                sipCallId = secondary.callId,
                                cellularCallId = cellId
                            )
                            scheduleCrossTransportTimeout(token)
                        }
                        cellularCallManager.toggleHold()
                    }
                    else -> Unit
                }
            }
            UnifiedCallActionPlanner.SwapAction.SIP_HOLD_CELLULAR_TOGGLE -> {
                // #449/#462: do not toggle cellular until the SIP hold is
                // CONFIRMED. A pending (unconfirmed) hold waits for its signal
                // or expiry; on timeout/rollback cellular stays untouched.
                // Register BEFORE issuing the hold so a reentrant confirmation
                // during setSipHold (ConfirmedWhileInFlight) completes it.
                when (UnifiedCallActionPlanner.CrossTransportSwapPolicy.sipPrimaryStep(
                    sipIsOnHold = primary.isOnHold,
                    sipHoldPending = primary.holdPending
                )) {
                    UnifiedCallActionPlanner.CrossTransportSwapPolicy.Step.TOGGLE_CELLULAR ->
                        cellularCallManager.toggleHold()
                    UnifiedCallActionPlanner.CrossTransportSwapPolicy.Step.WAIT_SIP_HOLD -> {
                        val token = crossTransportHolds.register(
                            kind = CrossTransportHoldTracker.Kind.SIP_HOLD_THEN_CELLULAR_TOGGLE,
                            sipCallId = primary.callId,
                            cellularCallId = secondary.callId
                        )
                        scheduleCrossTransportTimeout(token)
                    }
                    UnifiedCallActionPlanner.CrossTransportSwapPolicy.Step.HOLD_SIP_FIRST -> {
                        val token = crossTransportHolds.register(
                            kind = CrossTransportHoldTracker.Kind.SIP_HOLD_THEN_CELLULAR_TOGGLE,
                            sipCallId = primary.callId,
                            cellularCallId = secondary.callId
                        )
                        scheduleCrossTransportTimeout(token)
                        if (!setSipHold(primary.callId, true)) {
                            crossTransportHolds.cancel(token)
                        }
                    }
                    else -> Unit
                }
            }
            UnifiedCallActionPlanner.SwapAction.SIP_SWAP -> {
                // #1064: the user now decides who is on hold — a user swap
                // cancels merge staging (no automatic resume for a failed merge).
                mergeStagedPrimaryCallId = null
                // #1056: SIP+SIP swap — hold the active SIP leg first and
                // resume the other only on CONFIRMED hold (the same
                // never-act-before-confirmed rule as cross-transport).
                // Register BEFORE issuing the hold so a reentrant
                // confirmation completes it. Full leg infos live in the
                // SIP slots (callState's secondary is a light summary);
                // direction keys on the active slot's confirmed hold.
                val primarySip = _sipActiveCall.value?.takeIf { it.callId == primary.callId }
                val secondarySip = _sipSecondaryLeg.value?.takeIf { it.callId == secondary.callId }
                if (primarySip != null && secondarySip != null) {
                val heldLeg = if (primarySip.isOnHold) secondarySip else primarySip
                val resumeLeg = if (primarySip.isOnHold) primarySip else secondarySip
                when (UnifiedCallActionPlanner.CrossTransportSwapPolicy.sipPrimaryStep(
                    sipIsOnHold = heldLeg.isOnHold,
                    sipHoldPending = heldLeg.holdPending
                )) {
                    UnifiedCallActionPlanner.CrossTransportSwapPolicy.Step.TOGGLE_CELLULAR -> {
                        // Held leg already confirmed held: resume the other now.
                        setSipHold(resumeLeg.callId, false)
                    }
                    UnifiedCallActionPlanner.CrossTransportSwapPolicy.Step.WAIT_SIP_HOLD -> {
                        val token = crossTransportHolds.register(
                            kind = CrossTransportHoldTracker.Kind.SIP_HOLD_THEN_SIP_RESUME,
                            sipCallId = heldLeg.callId,
                            cellularCallId = null,
                            secondarySipCallId = resumeLeg.callId
                        )
                        scheduleCrossTransportTimeout(token)
                    }
                    UnifiedCallActionPlanner.CrossTransportSwapPolicy.Step.HOLD_SIP_FIRST -> {
                        val token = crossTransportHolds.register(
                            kind = CrossTransportHoldTracker.Kind.SIP_HOLD_THEN_SIP_RESUME,
                            sipCallId = heldLeg.callId,
                            cellularCallId = null,
                            secondarySipCallId = resumeLeg.callId
                        )
                        scheduleCrossTransportTimeout(token)
                        if (!setSipHold(heldLeg.callId, true)) {
                            crossTransportHolds.cancel(token)
                        }
                    }
                    else -> Unit
                }
                }
            }
            UnifiedCallActionPlanner.SwapAction.FLIP_RINGING_FRONT -> {
                // #1050: both legs ringing — flip which call Answer/Decline
                // act on by recording the secondary (non-front) leg as
                // front. No hold/resume is issued (resuming a ringing SIP
                // leg would answer it). Repeated taps toggle: after the
                // flip the other leg is secondary. The composer honors
                // the front id only while both legs still ring.
                ringingFrontCallId.value = secondary.callId
            }
            UnifiedCallActionPlanner.SwapAction.NONE -> Unit
        }
    }

    /**
     * Issue #59 participant control: ends one live conference leg through the
     * existing hangup path (secondary-leg clear / conferenceLegEnded keeps
     * the primary snapshot alive while legs remain). No-op for non-conference
     * calls, unknown legs, and already-ended legs.
     */
    fun endConferenceParticipant(legCallId: String) {
        val primary = _sipActiveCall.value ?: return
        if (!primary.isConference) return
        val leg = primary.conferenceLegs.firstOrNull { it.callId == legCallId } ?: return
        if (leg.ended) return
        // Issue #59: leaving a conference removes the participant from the
        // mix first; hangup is the fallback only when the engine refuses
        // removal, so the remaining legs keep their audio either way.
        val removed = runCatching { engine?.removeParticipant(legCallId) == true }.getOrDefault(false)
        if (!removed) {
            hangupSipCall(legCallId)
        }
    }

    // Issue #60: consent-based local recording wiring. Recording starts only
    // through toggleSipRecording (persisted opt-in + explicit tap + engine
    // support + RECORD_AUDIO), writes only inside the private recordings
    // directory, and stops on call end (clearSipActiveCall hook below).
    // State follows the engine-confirmed start/stop results, never the tap.
    private val _sipRecordingActive = MutableStateFlow(false)
    val sipRecordingActive: StateFlow<Boolean> = _sipRecordingActive.asStateFlow()
    // NPU-transcript spike indicator: true while the debug PCM tap is tapped
    // onto at least one live SIP call with the dev toggle on. The product
    // captions marker (DESIGN-C 5.5) is slice I; this stays the debug-WAV one.
    private val _transcriptTapActive = MutableStateFlow(false)
    val transcriptTapActive: StateFlow<Boolean> = _transcriptTapActive.asStateFlow()
    // #60 slice C follow-up: re-post the ongoing notification whenever the
    // recording state transitions, so its marker never goes stale mid-call.
    // Declared here (after _sipRecordingActive above), NOT inside the init
    // block at the top of this class: init runs in source order and the
    // Main.immediate scope would execute the collect inline during
    // construction, dereferencing this flow before it is initialized.
    private val recordingNotificationRepostJob = scope.launch {
        _sipRecordingActive.collect {
            _sipActiveCall.value?.let { call ->
                SipForegroundService.showOngoingCallNotification(appContext, call)
            }
        }
    }

    // #1489: the saved name arrives after the first post, and contacts change while a call is up.
    private val contactNameJob = CallPeers.follow(appContext, scope, _sipActiveCall, _sipSecondaryLeg) {
        _sipActiveCall.value?.let { SipForegroundService.refreshCallNotification(appContext, sipScamVerdictLive(it)) }
        for (leg in listOfNotNull(_sipActiveCall.value, _sipSecondaryLeg.value)) {
            sipConnections[leg.callId]?.setCallerDisplayName(
                CallPeers.telecomName(leg.remoteNumber, appContext), TelecomManager.PRESENTATION_ALLOWED
            )
        }
    }

    // #834: same re-post rule for the captions marker (DESIGN-C 5.5): the
    // notification follows LIVE/PAUSED transitions, never "a tapped call
    // exists", and carries no transcript text.
    private val captionsNotificationRepostJob = scope.launch {
        _captionsActive.collect {
            _sipActiveCall.value?.let { call ->
                SipForegroundService.showOngoingCallNotification(appContext, call)
            }
        }
    }

    private var recordingCallId: String? = null
    private var currentRecordingName: String? = null

    private fun recordingsDirectory(): File =
        File(appContext.filesDir, RECORDINGS_DIR_NAME).apply { mkdirs() }

    /** File name of the current/last recording in private storage, if any. */
    fun currentRecordingFileName(): String? = currentRecordingName

    /**
     * Whether the record tile is usable right now (issue #60): active SIP
     * call, persisted opt-in, engine-confirmed support, permission granted.
     * The explicit per-call consent is the tap itself, applied in
     * [toggleSipRecording]; this only pre-gates the tile.
     */
    fun recordingTileNow(recordAudioGranted: Boolean): Boolean {
        val info = _sipActiveCall.value ?: return false
        return recordingTileEnabled(
            call = info,
            consentGiven = settingsRepository.isRecordingConsentEnabled(),
            engineSupports = org.evensteven.phone.ui.incall.engineRecordingSupported(
                reported = engine?.canRecordCall() ?: false,
                verifiedOnDevice = false
            ),
            recordAudioGranted = recordAudioGranted
        )
    }

    /**
     * Starts recording when inactive, stops it when active (issue #60).
     * 1.2.0 no-record-capability (REC-OFF27-BLOCKER4): every recording path is
     * disabled even when the persisted opt-in is saved ON, so this refuses
     * immediately — before any engine call, re-INVITE or file work — and logs
     * the category-token refusal once (never a call id, path, or number).
     * Returns false; recording never starts through this path.
     */
    fun toggleSipRecording(explicitTapConsent: Boolean, recordAudioGranted: Boolean): Boolean {
        onSipLog("sip_recording_start_refused")
        return false
    }

    /** Publishes FAILED record state on the live snapshot (#60 model wiring). */
    private fun publishRecordingFailed(callId: String) {
        updateSipCallById(callId) { current ->
            SipCallTransitions.recordingFailed(current, callId)
        }
    }

    /**
     * Permission-loss lifecycle stop (#60): when RECORD_AUDIO is no longer
     * granted while recording, stop engine-confirmed and discard the
     * partial (publishing marketable audio captured without permission
     * would be worse than discarding it).
     */
    fun reconcileRecordingPermission(recordAudioGranted: Boolean) {
        if (recordAudioGranted || !_sipRecordingActive.value) return
        val callId = recordingCallId ?: return
        runCatching { engine?.stopRecording(callId) }
        currentRecordingName?.let { discardRecordingPartial(recordingsDirectory(), it) }
        recordingCallId = null
        currentRecordingName = null
        _sipRecordingActive.value = false
        updateSipCallById(callId) { current ->
            SipCallTransitions.recordingStopped(current, callId)
        }
        onSipLog("sip_recording_stopped_permission_lost")
    }

    /**
     * User stop (issue #60). Clears state only on engine-confirmed stop.
     * On confirmed stop the partial is published (rename, non-empty only)
     * and the FINAL name is retained so explicit deletion stays reachable;
     * an empty/failed publish discards the partial instead.
     *
     * 1.2.0 no-record-capability (REC-OFF27-BLOCKER4): recording never starts,
     * so with nothing active this is a safe no-op that returns false without
     * touching the engine; the engine-confirmed stop path is kept only for a
     * state that cannot arise.
     */
    fun stopSipRecording(): Boolean {
        if (!_sipRecordingActive.value) return false
        val callId = recordingCallId ?: return false
        val eng = engine
        val stopped = runCatching { eng?.stopRecording(callId) == true }.getOrDefault(false)
        if (!stopped && eng != null) return false
        val dir = recordingsDirectory()
        // Issue #60 (checker): publish ONLY on an engine-confirmed stop. A
        // missing engine cannot confirm, so the partial is discarded
        // instead of renamed into a plausible-looking final file.
        currentRecordingName = if (stopped) {
            currentRecordingName?.let { publishRecording(dir, it) }
        } else {
            currentRecordingName?.let { discardRecordingPartial(dir, it); null }
        }
        recordingCallId = null
        _sipRecordingActive.value = false
        updateSipCallById(callId) { current ->
            SipCallTransitions.recordingStopped(current, callId)
        }
        onSipLog("sip_recording_stopped")
        return true
    }

    /**
     * Issue #60: recording is ACTIVE-only, so a hold of the recorded call
     * stops it through [stopSipRecording] (publish only on an engine-confirmed
     * stop) no matter which side initiated the hold. Shared by the confirmed
     * local hold and the remote hold callback; a signal for another leg or
     * after the stop is a no-op.
     */
    private fun stopRecordingForHold(callKey: String) {
        if (holdStopsRecording(_sipRecordingActive.value, recordingCallId, callKey)) {
            stopSipRecording()
        }
    }

    /**
     * Call-end stop (issue #60): the call is ending, so recording state is
     * cleared even if the engine stop reports failure — the engine is
     * tearing the call down anyway. Scoped to the recording call only.
     *
     * 1.2.0 no-record-capability (REC-OFF27-BLOCKER4): recording never starts,
     * so with nothing active this is a safe no-op without engine calls.
     */
    private fun stopSipRecordingForCallEnd(callId: String) {
        if (recordingCallId != callId) return
        if (!_sipRecordingActive.value) return
        val stopped = runCatching { engine?.stopRecording(callId) == true }.getOrDefault(false)
        recordingCallId = null
        // Issue #60 (checker): same publish gate as user stop — only an
        // engine-confirmed stop publishes; otherwise the partial (possibly
        // truncated mid-write by teardown) is discarded, never renamed.
        val dir = recordingsDirectory()
        currentRecordingName = if (stopped) {
            currentRecordingName?.let { publishRecording(dir, it) }
        } else {
            currentRecordingName?.let { discardRecordingPartial(dir, it); null }
        }
        _sipRecordingActive.value = false
        onSipLog("sip_recording_stopped_call_ended")
    }

    /**
     * Explicit deletion path (issue #60): deletes one finished recording
     * strictly inside the private recordings directory. Refuses while the
     * named file is the active recording (stop first).
     */
    fun deleteSipRecording(fileName: String): Boolean {
        if (_sipRecordingActive.value && currentRecordingName == fileName) return false
        val target = recordingDeleteTarget(recordingsDirectory(), fileName) ?: return false
        return runCatching { !target.exists() || target.delete() }.getOrDefault(false)
    }

    /**
     * Finished recordings in private storage, newest first (#60 slice B;
     * names+sizes only). The active recording's partial is never listed
     * (published finals only); the active final name is excluded
     * defensively while recording.
     */
    fun listSipRecordings(): List<org.evensteven.phone.data.RecordingFileEntry> {
        val activeFinal = currentRecordingName?.let { org.evensteven.phone.data.recordingFinalName(it) }
        return org.evensteven.phone.data.listRecordings(recordingsDirectory())
            .filter { it.name != activeFinal }
    }

    fun mergeConference() {
        val primary = callState.value.primaryCall
        if (primary == null) {
            onSipLog("mergeConference refused: no primary call")
            return
        }
        if (primary.transportType == CallTransportType.CELLULAR) {
            cellularCallManager.mergeConference()
            return
        }
        // #59 fix-4: SIP conference merge attempt (user-triggered). Only when planMerge==SIP_MERGE_READY.
        if (primary.transportType == CallTransportType.SIP) {
            val primarySip = _sipActiveCall.value ?: return
            val secondarySip = _sipSecondaryLeg.value ?: return
            val action = mergeActionInStagedOrder()
            if (action != MergeAction.SIP_MERGE_READY) {
                onSipLog("mergeConference refused: transport=" + primary.transportType.name)
                return
            }
            // Issue #60: recording is not conference-capable; stop (and
            // publish) it BEFORE the merge attempt so no conference audio
            // is ever captured into a non-conference recording.
            if (_sipRecordingActive.value) stopSipRecording()
            val eng = engine ?: run {
                onSipLog("sip_merge_failed reason=engine_unavailable")
                return
            }
            // Issue #59: unsupported combinations stay unavailable —
            // capability is checked before any engine merge attempt.
            if (!eng.canConference()) {
                onSipLog("sip_merge_failed reason=unsupported_engine")
                return
            }
            val ok = runCatching {
                eng.mergeIntoConference(listOf(primarySip.callId, secondarySip.callId))
            }.getOrElse {
                onSipLog("sip_merge_failed reason=exception")
                false
            }
            if (!ok) {
                // Preserve first leg exactly (no state change except logging). Second leg remains separate.
                onSipLog("sip_merge_failed reason=engine_rejected")
                return
            }
            // #834 (DESIGN-C 5.2): a conference merge ends captions for both
            // legs. Their bounded drains finalize in the background and the
            // call-history rows consume the transcripts at call end.
            stopCaptionPipeline(primarySip.callId)
            stopCaptionPipeline(secondarySip.callId)
            // Engine accepted: record both legs on the primary conference snapshot.
            // Secondary slot retained (no dedicated conference-call-id / per-participant model).
            _sipActiveCall.value = SipCallTransitions.conferenceMerged(
                current = _sipActiveCall.value ?: primarySip,
                callId = primarySip.callId,
                secondaryCallId = secondarySip.callId
            ) ?: primarySip.copy(
                isConference = true,
                conferenceCount = 2,
                canMerge = false
            )
            mergeStagedPrimaryCallId = null // merged: staging marker consumed
            onSipLog("sip_merge_started")
            return
        }
        val transportName = primary.transportType.name
        onSipLog("mergeConference refused: transport=" + transportName)
    }

    fun selectAudioRoute(route: AudioRoute) {
        val primary = callState.value.primaryCall ?: return
        when (primary.transportType) {
            CallTransportType.CELLULAR -> cellularCallManager.selectAudioRoute(route)
            CallTransportType.SIP -> {
                // #1160: this public entry is the user's own route pick
                // (tile/chooser). Record it for this call so the video
                // upgrade paths never override it with SPEAKER; system
                // dispatches go through selectSipAudioRoute directly
                // and never set this.
                _sipActiveCall.value?.let { sip ->
                    if (sip.callId == primary.callId && !sip.audioRouteChosenByUser) {
                        _sipActiveCall.value = sip.copy(audioRouteChosenByUser = true)
                    }
                    bluetoothHeadsetNoticeState = BluetoothHeadsetNoticePolicy.userPicked(
                        headsetNoticeStateFor(sip.callId), route == AudioRoute.BLUETOOTH, SystemClock.elapsedRealtime()
                    )
                    _bluetoothHeadsetNotice.value = null
                }
                selectSipAudioRoute(route)
            }
        }
    }

    /**
     * Issue #749: false means the digit was NOT transmitted (refused at any
     * gate or accepted-by-nothing). The in-call UI appends to its visible
     * buffer only on true, so a refused/failed send can never look entered.
     * Cellular true means the manager's gates (primary exists, callId
     * match, STATE_ACTIVE) passed and the tone player accepted the press
     * without throwing — there is no transmission confirmation on that
     * path, unlike SIP, but acceptance is received, never assumed.
     */
    fun sendDtmf(digit: Char): Boolean {
        val primary = callState.value.primaryCall
        if (primary == null) {
            onSipLog("DTMF refused: no primary call")
            return false
        }
        return when (primary.transportType) {
            CallTransportType.CELLULAR -> cellularCallManager.sendDtmf(primary.callId, digit)
            CallTransportType.SIP -> sendSipDtmf(primary.callId, digit)
        }
    }

    private fun resolveTransport(callId: String?, hint: CallTransportType?): CallTransportType? {
        val cellular = cellularCallManager.snapshot.value
        return UnifiedCallActionPlanner.resolveTransport(
            callId = callId,
            sipCallId = _sipActiveCall.value?.callId,
            sipSecondaryCallId = _sipSecondaryLeg.value?.callId,
            cellularPrimaryId = cellular.primary?.callId,
            cellularSecondaryId = cellularCallManager.quietNotifiedCallId?.takeIf { it == callId }
                ?: cellular.secondary?.callId,
            primaryTransport = callState.value.primaryCall?.transportType,
            transportHint = hint,
        )
    }

    // ---------------------------------------------------------------- SIP Engine Management

    // Issue #261: synchronized on the same monitor as disposeEngine (the
    // only decided-switch disposal boundary, called below) so the
    // observe-decide-dispose-install sequence is atomic against a concurrent
    // disposeEngine: a refused dispose keeps the old instance, a successful
    // one installs its replacement exactly once. Reentrant: the dispose call
    // below re-enters this same monitor on the same thread.
    @Synchronized
    private fun ensureEngine(): SipEngine? {
        val existing = engine
        // #834: keep the PCM tap availability in step with the captions
        // settings on every resolution (no-op on engines without a tap). The
        // EC filter name must be installed before a call's audio stream is
        // created, so a settings change applies to the next call.
        existing?.setPcmTapEnabled(captionsTapWanted())
        if (existing != null) {
            val availableEngines = engineFactoryRegistry.availableKinds
            val rawChoice = settingsRepository.current.sipEngineChoiceRaw
            val hasActiveOrPendingCall =
                _sipActiveCall.value != null ||
                    _sipSecondaryLeg.value != null ||
                    pendingSipOutgoing.isBusy()
            val currentKind = _activeEngineKind.value ?: EngineSelection.currentKind
            _activeEngineKind.value = currentKind
            val decision = engineFactoryRegistry.decideSwitch(
                rawPresent = rawChoice != null,
                raw = rawChoice,
                currentKind = currentKind,
                hasActiveOrPendingCall = hasActiveOrPendingCall,
            )
            if (decision != EngineSelection.EngineSwitchDecision.KEEP_CURRENT) {
                val key = Triple(decision, currentKind, hasActiveOrPendingCall)
                if (key != lastEngineSwitchDecisionKey) {
                    lastEngineSwitchDecisionKey = key
                    onSipLog("engine switch ${decision.name.lowercase(Locale.ROOT)} engine=${EngineSelection.logToken(currentKind)}")
                }
                if (decision == EngineSelection.EngineSwitchDecision.UNAVAILABLE) {
                    // Issue #47 gap: a switch request to an unavailable engine
                    // used to be silent while the running engine was kept.
                    // Surface the same localized message as the create path,
                    // latched so ensureEngine reads do not republish it.
                    val unavailableKey = Triple(rawChoice != null, rawChoice, availableEngines)
                    if (unavailableKey != lastUnavailableSelectionKey) {
                        lastUnavailableSelectionKey = unavailableKey
                        if (wasBaresipFallbackActive && EngineSelection.savedChoiceIsBaresip(rawChoice)) {
                            // #1300: keep the fallback notice, not the
                            // generic unavailable error, while saved
                            // BARESIP still says BARESIP (re-entry latch).
                            _sipEngineError.value = baresipFallbackNotice ?: appContext.getString(R.string.sip_engine_baresip_fallback_notice)
                        } else {
                            surfaceEngineUnavailable()
                            wasBaresipFallbackActive = false
                            baresipFallbackNotice = null
                        }
                    }
                } else {
                    // Requested kind is available: drop any stale error.
                    lastUnavailableSelectionKey = null
                    _sipEngineError.value = null
                }
                // Issue #46: this decided switch is the ONLY replacement
                // disposal boundary. Never dispose while a call is live or
                // pending, and only when the switch resolves to an available
                // kind that actually differs from the running instance.
                // disposeEngine silences the old instance for the replacement
                // (identity binding + terminal shutdown) and keeps it when
                // shutdown is refused, so never construct or fall back then.
                val replacement = engineFactoryRegistry.resolveSelection(
                    rawPresent = rawChoice != null,
                    raw = rawChoice,
                )
                val canReplace = !hasActiveOrPendingCall &&
                    replacement is Selection.Selected &&
                    replacement.kind != currentKind
                if (!canReplace || !disposeEngine("engineSwitch")) {
                    return existing
                }
                // #834: an engine rebind is a caption generation boundary.
                // No live call can exist here (canReplace above), so no
                // pipeline is running; the bump only poisons future stale
                // callbacks from the old engine instance.
                captionGeneration.incrementAndGet()
                // Old instance is terminally closed and its listener binding
                // invalidated: fall through and install the replacement below.
            } else {
                lastEngineSwitchDecisionKey = null
                // Requested kind is the running one: no pending error.
                lastUnavailableSelectionKey = null
                if (wasBaresipFallbackActive && EngineSelection.savedChoiceIsBaresip(rawChoice)) {
                    // #1300: the fallback notice must survive re-entries
                    // while the saved choice still says BARESIP: do not
                    // overwrite it with the generic unavailable error.
                    _sipEngineError.value = baresipFallbackNotice ?: appContext.getString(R.string.sip_engine_baresip_fallback_notice)
                } else {
                    _sipEngineError.value = null
                    wasBaresipFallbackActive = false
                    baresipFallbackNotice = null
                }
                return existing
            }
        }
        // Fail-closed factory seam (issue #47): the registry resolves the
        // persisted explicit choice against the injected factory map before
        // invoking anything. An unavailable/absent selection constructs
        // nothing, surfaces the localized unavailable message, and never
        // falls back to another engine. A failed construction likewise
        // starts no other engine and registers no account on one. One
        // deliberate exception (#1300): a saved BARESIP choice this build
        // cannot construct (native library not staged / not loadable)
        // falls back to the bundled default engine with a visible notice,
        // so the line registers instead of staying silently offline.
        val availableEngines = engineFactoryRegistry.availableKinds
        val rawChoice = settingsRepository.current.sipEngineChoiceRaw
        if (!EngineSelection.savedChoiceIsBaresip(rawChoice)) {
            // #1300: fallback latch belongs only to a saved BARESIP
            // choice; anything else (or none) clears it so the real
            // unavailable error can surface again.
            wasBaresipFallbackActive = false
            baresipFallbackNotice = null
        }
        // Issue #46 fix D wiring: bind listener to this specific engine instance.
        // The captured var is assigned only after construction returns, so any
        // callback arriving before assignment sees null and is dropped safely.
        // Identity precedent: requestSipEnd (engine === owner).
        // Both fields are set on the main thread immediately after construction,
        // before any subsequent main-thread callback dispatch.
        var createdInstance: SipEngine? = null
        val binding = EngineBinding(this) { val c = createdInstance; c != null && engine === c }
        fun applyCreated(created: SipEngineFactoryRegistry.CreateResult.Created): SipEngine {
            val instance = created.engine
            createdInstance = instance
            instance.setPcmTapEnabled(captionsTapWanted())
            engine = instance
            _activeEngineKind.value = created.kind
            engineInitError = null
            _sipEngineError.value = null
            engineLogToken = EngineSelection.logToken(created.kind)
            lastUnavailableSelectionKey = null
            lastEngineSwitchDecisionKey = null
            wasBaresipFallbackActive = false
            baresipFallbackNotice = null
            onSipLog("engine=${engineLogToken}")
            val savedCodecs = settingsRepository.current.audioCodecPreferences
            if (savedCodecs.isNotEmpty()) {
                instance.applyAudioCodecPreferences(savedCodecs)
            }
            return instance
        }
        fun tryBaresipFallback(): SipEngine? {
            EngineSelection.fallbackKindAfterUnavailable(
                savedKind = EngineSelection.parseSavedKind(rawChoice),
                available = availableEngines,
                absentDefault = EngineSelection.currentKind,
            ) ?: return null
            return when (val fb = engineFactoryRegistry.createSelected(
                rawPresent = false,
                raw = null,
                listener = binding,
            )) {
                is SipEngineFactoryRegistry.CreateResult.Created -> {
                    val instance = applyCreated(fb)
                    surfaceBaresipFallbackNotice()
                    instance
                }
                else -> null
            }
        }
        val initial = engineFactoryRegistry.createSelected(
            rawPresent = rawChoice != null,
            raw = rawChoice,
            listener = binding,
        )
        if (initial is SipEngineFactoryRegistry.CreateResult.Unavailable ||
            initial is SipEngineFactoryRegistry.CreateResult.Failed
        ) {
            tryBaresipFallback()?.let { return it }
        }
        return when (val created = initial) {
            is SipEngineFactoryRegistry.CreateResult.Created -> applyCreated(created)
            is SipEngineFactoryRegistry.CreateResult.Unavailable -> {
                val key = Triple(rawChoice != null, rawChoice, availableEngines)
                if (key != lastUnavailableSelectionKey) {
                    lastUnavailableSelectionKey = key
                    val unavailableCategory = created.reason.name
                    onSipLog(
                        if (availableEngines.isEmpty()) "Engine unavailable: provider_missing"
                        else "Engine unavailable: $unavailableCategory"
                    )
                }
                surfaceEngineUnavailable()
                engineInitReason = created.reason.name
                null
            }
            is SipEngineFactoryRegistry.CreateResult.Failed -> {
                // Issue #47: a failed selection must be VISIBLE, in the
                // localized unavailable message (parity with the Unavailable
                // branch), not only a throwable simple-name in logs/account
                // status. The sanitized category stays in the log line;
                // no other factory is called and nothing falls back —
                // except the single saved-BARESIP fallback (#1300), which
                // tryBaresipFallback above already handled; reaching this
                // branch means even that failed, so the generic message
                // stands.
                surfaceEngineUnavailable()
                engineInitReason = created.errorCategory
                onSipLog("Engine init error: ${created.errorCategory}")
                null
            }
        }
    }

    /** #1300: visible notice after the saved-BARESIP -> default fallback in ensureEngine. */
    private fun surfaceBaresipFallbackNotice() {
        val msg = appContext.getString(R.string.sip_engine_baresip_fallback_notice)
        baresipFallbackNotice = msg
        wasBaresipFallbackActive = true
        engineInitError = null
        _sipEngineError.value = msg
        onSipLog("engine fallback: baresip unavailable, using linphone")
    }

    // #1300: saved-BARESIP fallback latch — notice text + active flag so
    // re-entries keep the fallback notice instead of the generic error.
    private var baresipFallbackNotice: String? = null
    private var wasBaresipFallbackActive: Boolean = false

    /**
     * Publishes the existing localized unavailable/construction message to
     * every consumer (inline call notice, engine-init status, settings UI).
     * Sanitized by construction: never the raw stored value or throwable text.
     */
    /** #834: whether a call's captions pipeline (or the debug WAV tap) wants PCM. */
    private fun captionsTapWanted(): Boolean =
        settingsRepository.isCaptionsEnabled() || settingsRepository.isTranscriptTapEnabled()

    /**
     * #834 K19: applies a captions / WAV-tap switch change to the LIVE call.
     *
     * OFF is a hard stop for transcript capture: the store gate closes first
     * (every in-flight partial/final/gap from already-decoded audio dies at
     * the one choke point), the generation is bumped (old keys stay dead even
     * if a backend re-emits), the engine sink is detached and, when the WAV
     * tap is off too, the native tap filter is disabled. The pipeline stays
     * alive so the pre-off transcript is still persisted at call end. ON
     * starts a new generation; a call that never had a pipeline gets one.
     *
     * The WAV tap follows its OWN switch: with captions off but the tap on,
     * PCM keeps flowing only to the WAV sink (the pipeline's drain does not
     * push to the backend and closes an open PULL pipe).
     */
    private fun applyCaptionsSettings() {
        val captionsOn = settingsRepository.isCaptionsEnabled()
        val wavOn = settingsRepository.isTranscriptTapEnabled()
        val wanted = captionsOn || wavOn
        val callKey = _sipActiveCall.value?.callId ?: _sipSecondaryLeg.value?.callId
        val connected = (_sipActiveCall.value?.callId == callKey &&
            (_sipActiveCall.value?.connectedAtMs ?: 0L) > 0L) ||
            (_sipSecondaryLeg.value?.callId == callKey &&
                (_sipSecondaryLeg.value?.connectedAtMs ?: 0L) > 0L)
        if (callKey != null && wanted && connected && captionPipelines[callKey] == null) {
            startCaptionPipeline(callKey)
        }
        // The other call too: captions off ends them there as well.
        captionPipelines.forEach { (key, other) ->
            if (key != callKey) {
                other.setGeneration(captionGeneration.incrementAndGet())
                other.setCaptionsOn(captionsOn)
            }
        }
        val pipeline = callKey?.let { captionPipelines[it] }
        if (callKey != null && pipeline != null) {
            // Bump on every switch: a resumed pipeline never accepts a key
            // minted before the toggle.
            pipeline.setGeneration(captionGeneration.incrementAndGet())
            pipeline.setCaptionsOn(captionsOn)
            if (!captionsOn) {
                _liveCaptions.value = null
                _captionsActive.value = false
            }
            if (!wanted) engine?.setPcmTapSink(callKey, null)
            engine?.setPcmTapEnabled(wanted)
            if (wanted && connected) engine?.setPcmTapSink(callKey, pipeline)
            if (wavOn) transcriptTap.tapStarted(callKey) else transcriptTap.tapStopped(callKey)
            _transcriptTapActive.value = wavOn
        } else {
            engine?.setPcmTapEnabled(wanted)
        }
    }

    private fun surfaceEngineUnavailable() {
        val msg = appContext.getString(R.string.route_err_sip_engine_unavailable)
        engineInitError = msg
        _lastCallError.value = StrictErrorState(message = msg)
        _sipEngineError.value = msg
    }

    /**
     * Persists the user's engine choice through the existing repository
     * writer and reuses [ensureEngine]/[EngineSelection.decideSwitch]: the
     * switch applies immediately when idle and stays deferred while a call
     * or outgoing request is pending. Accounts are re-synced only when the
     * running instance actually changed.
     */
    fun requestSipEngine(kind: SipEngineKind) {
        settingsRepository.setSipEngineChoiceRaw(kind.name)
        val previous = engine
        val current = ensureEngine()
        if (current != null && current !== previous) {
            current.syncAccounts(sipAccountRepository.getAccounts())
        }
    }

    fun getSipAudioCodecs(): List<AudioCodecInfo> {
        val eng = ensureEngine() ?: return emptyList()
        return eng.getAudioCodecs()
    }

    fun updateAudioCodecPreferences(preferences: List<AudioCodecPreference>) {
        settingsRepository.setAudioCodecPreferences(preferences)
        engine?.applyAudioCodecPreferences(preferences)
    }

    fun sendSipMessage(
        accountId: String,
        target: String,
        body: String,
        displayName: String = ""
    ): VoipMessageSendResult {
        val cleanTarget = target.trim()
        val cleanBody = body.trim()
        if (!VoipMessageRepository.isValidSipMessageTarget(cleanTarget)) {
            return VoipMessageSendResult.Failed(appContext.getString(R.string.msg_err_invalid_target))
        }
        if (cleanBody.isEmpty()) {
            return VoipMessageSendResult.Failed(appContext.getString(R.string.msg_err_empty_body))
        }

        // Fail-closed: strictly validate the exact requested SIP account is enabled & REGISTERED.
        val account = sipAccountRepository.getAccounts().firstOrNull { it.id == accountId }
        val status = _accountStatuses.value[accountId]
        when (val gate = SipCallGuards.gateForMessage(
            accountExists = account != null,
            accountEnabled = account?.enabled ?: false,
            status = status
        )) {
            SipCallGuards.MessageAccountGate.Ok -> Unit
            SipCallGuards.MessageAccountGate.Missing -> return VoipMessageSendResult.Failed(
                appContext.getString(R.string.msg_err_account_missing, RAW_ACCOUNT_MISSING)
            )
            SipCallGuards.MessageAccountGate.Disabled -> return VoipMessageSendResult.Failed(
                appContext.getString(R.string.msg_err_account_disabled, account!!.effectiveLabel, RAW_ACCOUNT_DISABLED)
            )
            is SipCallGuards.MessageAccountGate.NotOnline -> {
                val raw = SipCallGuards.rawAccountState(gate.state, gate.detail)
                val reason = if (CertDateClockSkew.isClockSkewText(gate.detail)) {
                    "${appContext.getString(R.string.cert_date_wrong)}\n$raw"
                } else {
                    raw
                }
                return VoipMessageSendResult.Failed(
                    appContext.getString(R.string.msg_err_account_offline, account!!.effectiveLabel, reason)
                )
            }
        }
        val usableAccount = account!!
        val registeredStatus = status!!

        // A text that cannot be saved would leave with no row and no visible outcome.
        if (voipMessageRepository?.isWritable == false) {
            return VoipMessageSendResult.Failed(appContext.getString(R.string.msg_err_store_unavailable))
        }

        // Issue #42: what does not fit one SMS leaves through the line's
        // provider service (if it has one), the same for every SIP engine.
        when (ProviderSendPolicy.choose(cleanTarget, cleanBody, emptyList(), providerMessages?.isReady(accountId) == true)) {
            ProviderSendPolicy.Way.SIP -> Unit
            ProviderSendPolicy.Way.PROVIDER -> return sendThroughProvider(usableAccount, cleanTarget, cleanBody, displayName, emptyList())
            ProviderSendPolicy.Way.TOO_LARGE -> return VoipMessageSendResult.Failed(appContext.getString(R.string.msg_err_too_large))
        }

        // #1457: an ambiguous recipient must not leave through SIP either, and
        // no fallback re-route (provider, SIP split) may carry it. The provider
        // route above already refuses inside the port, before any request.
        if (providerMessages?.isReady(accountId) == true) {
            val refusedReason = VoipMsRecipientGuard.refusal(cleanTarget)
            if (refusedReason != null) return VoipMessageSendResult.Failed(refusedReason)
        }

        val eng = ensureEngine()
            ?: return VoipMessageSendResult.Failed(appContext.getString(R.string.msg_err_engine_unavailable, engineInitReason))
        val canonicalRemote = VoipMessageRepository.canonicalizeRemoteAddress(cleanTarget, usableAccount.domain)
        val canonicalThreadKey = VoipMessageRepository.threadKeyOf(accountId, canonicalRemote, usableAccount.domain)

        // #747: on a plain SIP line a text that does not fit one SMS leaves as
        // "(n/m)" pieces. The thread keeps ONE row with the whole text.
        when (val plan = counterJoinSplitSeam?.planPieces(cleanBody)) {
            is Plan.Refused ->
                return VoipMessageSendResult.Failed(appContext.getString(R.string.counterjoin_too_many_parts))
            is Plan.Pieces -> if (plan.bodies.size >= 2) {
                val label = displayName.trim().ifBlank { canonicalRemote.substringBefore('@').ifBlank { canonicalRemote } }
                return sendCounterJoinPieces(
                    accountId, cleanTarget, canonicalRemote, canonicalThreadKey, label, cleanBody, plan.bodies
                )
            }
            null -> Unit
        }

        val label = displayName.trim().ifBlank { canonicalRemote.substringBefore('@').ifBlank { canonicalRemote } }
        // Stored first: with a full disk the text would leave without a row and without an outcome.
        val row = voipMessageRepository?.let { repo ->
            repo.recordBeforeSending(
                accountId = accountId,
                remoteAddress = canonicalRemote,
                remoteDisplayName = label,
                body = cleanBody,
                transport = VoipMessageTransport.SIP_SIMPLE
            ) ?: return VoipMessageSendResult.Failed(appContext.getString(R.string.msg_err_store_unavailable))
        }
        row?.let { armSipMessageDeadline(it.id) }
        val msgId = eng.sendSipMessage(accountId, cleanTarget, cleanBody)
        return if (msgId != null) {
            row?.let { voipMessageRepository?.linkEngineId(msgId, it.id) }
            VoipMessageSendResult.Dispatched(row?.id ?: msgId, canonicalThreadKey)
        } else {
            // The account is registered here; the engine only answers null.
            val err = appContext.getString(
                R.string.msg_err_engine_refused,
                SipCallGuards.rawAccountState(registeredStatus.state, registeredStatus.detail)
            )
            row?.let { voipMessageRepository?.settleSipSend(it.id, VoipMessageStatus.FAILED, err) }
            VoipMessageSendResult.Failed(err, storedInThread = voipMessageRepository != null)
        }
    }

    /** Always taken with a time limit, so it ends by itself. */
    private val counterJoinWakeLock by lazy {
        (appContext.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "EvenSteven:longText")
            .apply { setReferenceCounted(false) }
    }

    /** #747: sends the pieces of one long text; its single row shows the outcome of all of them. */
    private val counterJoinSender by lazy {
        CounterJoinSender(
            clockMs = { SystemClock.elapsedRealtime() },
            pacer = CounterJoinPacer({ SystemClock.elapsedRealtime() }),
            confirmTimeoutMs = SIP_MESSAGE_CONFIRM_TIMEOUT_MS,
            schedule = { delayMs, action ->
                // A sleeping phone would stretch the gap past the receiver's join window.
                runCatching { counterJoinWakeLock.acquire(delayMs + COUNTER_JOIN_WAKE_MARGIN_MS) }
                scope.launch {
                    delay(delayMs)
                    action()
                }
            },
            sendPiece = { request, piece ->
                runCatching { ensureEngine()?.sendSipMessage(request.accountId, request.target, piece) }
                    .onFailure { Log.w(TAG, "SIP MESSAGE piece: engine threw ${it.javaClass.simpleName}") }
                    .getOrThrow()
            },
            report = ::recordCounterJoinProgress,
            unclaimedStatus = { id, status, detail ->
                settleSipMessage(id, VoipMessageStatus.valueOf(status.name), detail)
            }
        )
    }

    private fun sendCounterJoinPieces(
        accountId: String,
        target: String,
        canonicalRemote: String,
        threadKey: String,
        label: String,
        text: String,
        pieces: List<String>
    ): VoipMessageSendResult {
        // The row exists before the first piece leaves, so no outcome can be lost;
        // a text that cannot be stored does not leave.
        val rowId = SipMessageOutcomePolicy.PIECES_ROW_PREFIX + java.util.UUID.randomUUID()
        voipMessageRepository?.let { repo ->
            repo.recordBeforeSending(
                accountId = accountId,
                remoteAddress = canonicalRemote,
                remoteDisplayName = label,
                body = text,
                transport = VoipMessageTransport.SIP_SIMPLE,
                externalId = rowId,
                status = VoipMessageStatus.QUEUED,
                errorDetail = appContext.getString(R.string.counterjoin_sent_k_of_m, 0, pieces.size)
            ) ?: return VoipMessageSendResult.Failed(appContext.getString(R.string.msg_err_store_unavailable))
        }
        counterJoinSender.start(CounterJoinRequest(rowId, accountId, target, canonicalRemote), pieces)
        // Dispatched means "the row now carries the outcome", also when the
        // first piece was refused at once: that row then already shows FAILED.
        return VoipMessageSendResult.Dispatched(rowId, threadKey)
    }

    private fun recordCounterJoinProgress(rowId: String, progress: CounterJoinProgress) {
        val kOfM = appContext.getString(R.string.counterjoin_sent_k_of_m, progress.kSent, progress.m)
        val (status, detail) = when (progress) {
            // QUEUED = some pieces were never handed to the engine; SENDING =
            // the last one was. After a process death this decides between
            // FAILED and UNKNOWN (SipMessageOutcomePolicy.afterRestart).
            is CounterJoinProgress.InProgress ->
                (if (progress.lastPieceLeaving) VoipMessageStatus.SENDING else VoipMessageStatus.QUEUED) to kOfM
            is CounterJoinProgress.Sent -> VoipMessageStatus.SENT to ""
            is CounterJoinProgress.NotConfirmed -> VoipMessageStatus.UNKNOWN to kOfM
            is CounterJoinProgress.Failed -> {
                val reason = when (progress.reason) {
                    CounterJoinSequencer.StopReason.PacerRefused -> appContext.getString(R.string.counterjoin_pacer_refused)
                    CounterJoinSequencer.StopReason.EngineRefused ->
                        appContext.getString(R.string.msg_err_engine_refused, "").trim()
                    CounterJoinSequencer.StopReason.Unanswered -> appContext.getString(R.string.msg_status_not_confirmed)
                    CounterJoinSequencer.StopReason.PieceFailed -> progress.detail
                }
                VoipMessageStatus.FAILED to listOf(kOfM, reason).filter { it.isNotBlank() }.joinToString(" — ")
            }
        }
        voipMessageRepository?.settleSipSend(rowId, status, detail)
    }

    /**
     * #747: plain characters for curly quotes and long dashes, when that makes
     * [body] leave in fewer pieces; null when there is nothing to offer (also
     * on a line whose provider service carries long texts itself).
     */
    fun counterJoinOffer(accountId: String, target: String, body: String): Analysis? {
        val seam = counterJoinSplitSeam ?: return null
        if (sipAccountRepository.getAccount(accountId) == null) return null
        val text = body.trim()
        val ready = providerMessages?.isReady(accountId) == true
        // #1457: no split-offer for a recipient this line must not target.
        if (ready && VoipMsRecipientGuard.refusal(target.trim()) != null) return null
        if (ProviderSendPolicy.choose(target.trim(), text, emptyList(), ready) != ProviderSendPolicy.Way.SIP) return null
        return seam.analysis(text)?.takeIf { it.savesPieces }
    }

    /** #747: which unsent texts were already asked about; it outlives the screen that asked. */
    val counterJoinOfferState = CounterJoinOfferState()

    /**
     * Pictures, with optional text, on a line with a provider service. There
     * is no SIP form of this, so without the service nothing is sent.
     */
    fun sendPictures(accountId: String, target: String, body: String, displayName: String, pictures: List<ProviderMedia>): VoipMessageSendResult {
        val account = sipAccountRepository.getAccounts().firstOrNull { it.id == accountId }
            ?: return VoipMessageSendResult.Failed(appContext.getString(R.string.msg_err_account_missing, RAW_ACCOUNT_MISSING))
        if (!account.enabled) {
            return VoipMessageSendResult.Failed(
                appContext.getString(R.string.msg_err_account_disabled, account.effectiveLabel, RAW_ACCOUNT_DISABLED)
            )
        }
        val ready = providerMessages?.isReady(accountId) == true
        if (pictures.isEmpty() || ProviderSendPolicy.choose(target, body, pictures.map { it.bytes.size }, ready) != ProviderSendPolicy.Way.PROVIDER) {
            return VoipMessageSendResult.Failed(appContext.getString(R.string.msg_err_too_large))
        }
        return sendThroughProvider(account, target.trim(), body.trim(), displayName, pictures)
    }

    private fun sendThroughProvider(
        account: SipAccount,
        target: String,
        body: String,
        displayName: String,
        pictures: List<ProviderMedia>
    ): VoipMessageSendResult {
        // A text that cannot be saved would leave with no row and no visible outcome.
        if (voipMessageRepository?.isWritable == false) {
            return VoipMessageSendResult.Failed(appContext.getString(R.string.msg_err_store_unavailable))
        }
        val remote = providerThreadAddress(
            target, account.domain, voipMessageRepository?.remoteAddresses(account.id).orEmpty()
        )
        val label = displayName.trim().ifBlank { remote.substringBefore('@') }
        val stored = providerMessages!!.send(account.id, remote, label, body, pictures)
            ?: return VoipMessageSendResult.Failed(appContext.getString(R.string.msg_err_store_unavailable))
        return VoipMessageSendResult.Dispatched(stored.id, stored.threadKey)
    }

    fun syncSipAccounts(accounts: List<SipAccount>) {
        if (accounts.none { it.enabled }) {
            engine?.removeAll()
            _accountStatuses.value = emptyMap()
            SipForegroundService.updateStatusNotification(appContext)
            return
        }
        val eng = ensureEngine()
        if (eng == null) {
            val err = engineInitError ?: "Engine init failed"
            _accountStatuses.value = accounts.filter { it.enabled }.associate {
                it.id to AccountStatus(it.id, RegistrationState.ERROR, err)
            }
            return
        }
        eng.syncAccounts(accounts)
        val ids = accounts.filter { it.enabled }.map { it.id }.toSet()
        _accountStatuses.value = _accountStatuses.value.filterKeys { it in ids }
    }

    fun refreshSipRegistrations() {
        val eng = ensureEngine() ?: return
        eng.syncAccounts(sipAccountRepository.getAccounts())
        eng.refreshRegistrations()
    }

    fun onDnsServersChanged(dns: List<String>) {
        val eng = engine ?: return
        eng.onDnsServers(dns)
    }

    fun onAppForeground() {
        providerMessages?.requestSync()
        engine?.onAppForeground()
    }

    fun onNetworkAvailable() {
        providerMessages?.requestSync()
        val accounts = sipAccountRepository.getAccounts()
        if (accounts.none { it.enabled }) return
        val eng = ensureEngine() ?: return
        eng.syncAccounts(accounts)
        eng.onNetworkAvailable()
    }

    /**
     * #1241 owner decision: the phone knows its own network is gone (no
     * network with INTERNET). Arms the single ~30 s grace timer from the
     * loss; duplicate loss reports while it is armed neither restart nor
     * extend it (one timer per loss event).
     */
    fun onOwnNetworkLost() {
        ownNetworkLossGrace.onLocalLoss(SystemClock.elapsedRealtime())
        onSipLog("own_network_lost_grace_armed")
    }

    /**
     * #1241: network is back. Cancels the pending end (the stale timer) and,
     * when a grace was armed, restarts the media windows so a stale confirmed
     * loss cannot end the call right after recovery. Only a new loss re-arms
     * the grace; remote-only silence with the own network fine is untouched.
     */
    fun onOwnNetworkBack() {
        val wasArmed = ownNetworkLossGrace.isArmed()
        ownNetworkLossGrace.onNetworkBack(SystemClock.elapsedRealtime())
        onSipLog("own_network_back_grace_cancelled")
        // Recovery cancels a pending loss-driven end (stale timer).
        pendingGraceIncomingEnds.clear()
        if (wasArmed) resetMediaWatchdogWindows(SystemClock.elapsedRealtime())
    }

    /** #1241 recovery: restart the media-health windows from [nowMs]. */
    private fun resetMediaWatchdogWindows(nowMs: Long) {
        mediaHealth = MediaHealthMonitor()
        mediaHealth.start(nowMs)
        mediaLastState = MediaHealthState.NOT_MONITORING
    }

    /**
     * Issue #52/#53: invoked on the main thread when the SOCKS5+TURN network
     * plugin has rebound its sockets/TURN allocations after a network change.
     * Triggers an in-dialog re-INVITE on active calls bound to [relayKey] and
     * refreshes registrations on whichever SIP engine is active.
     */
    fun onSocksTurnRelayRebound(relayKey: String) {
        onSipLog("SOCKS+TURN relay rebound — refreshing active calls")
        val eng = engine ?: return
        eng.reinviteActiveRelayCalls(relayKey)
        eng.refreshRegistrations()
    }

    /**
     * Issue #52/#53: invoked on the main thread when the SOCKS5+TURN network
     * plugin suffers an unrecoverable TURN media/refresh failure. Terminates
     * affected calls fail-closed on whichever SIP engine is active; never
     * falls back to direct media and never logs [relayKey] or raw [reason].
     */
    fun onSocksTurnRelayMediaFailed(relayKey: String, reason: String) {
        // Reason codes are fixed bridge constants (never raw error
        // text); the certificate-date codes (skewed device clock, #625),
        // turn-auth-failed (credential/nonce rejections) and sip-leg-lost
        // are allowlisted so those failures stay diagnosable from the SIP log.
        val reasonSuffix = if (
            reason == "tls-cert-date-expired" ||
                reason == "tls-cert-date-not-yet-valid" ||
                reason == "turn-auth-failed" ||
                reason == "sip-leg-lost"
        ) {
            " reason=$reason"
        } else {
            ""
        }
        if (listOfNotNull(_sipActiveCall.value, _sipSecondaryLeg.value).any { !mayAppEndCall(it) }) {
            // The call stays up without a direct media path; a relay that
            // comes back refreshes it (onSocksTurnRelayRebound).
            onSipLog("SOCKS+TURN media relay lost — call kept$reasonSuffix")
            return
        }
        onSipLog("SOCKS+TURN media relay lost — terminating affected calls (fail-closed)$reasonSuffix")
        engine?.terminateRelayCallsOnFailure(relayKey, reason)
    }

    fun onPushWakeReceived() {
        providerMessages?.requestSync()
        val accounts = sipAccountRepository.getAccounts()
        if (accounts.none { it.enabled }) return
        val eng = ensureEngine() ?: return
        eng.syncAccounts(accounts)
        eng.onPushWake()
    }

    fun reconnectAllSip() {
        val eng = ensureEngine() ?: return
        eng.removeAll()
        eng.syncAccounts(sipAccountRepository.getAccounts())
    }

    fun stopAllSip() {
        // #834: service teardown closes every captions pipeline (per-call end
        // hooks may not run on abrupt teardown).
        captionPipelines.keys.toList().forEach { stopCaptionPipeline(it) }
        engine?.removeAll()
        _accountStatuses.value = emptyMap()
    }

    /**
     * Issue #46 fix D: coordinator-owned engine disposal boundary.
     *
     * Sequence (must hold as written):
     * 1) Take/clear pending outgoing FIRST so a late Telecom/outgoing
     *    callback cannot resurrect engine work mid-disposal.
     * 2) Call [SipEngine.shutdown] on the current engine instance.
     * 3) ONLY if shutdown() returns true (instance terminally closed):
     *    detach engine reference, clear SIP active-call/connections/
     *    account-status state (mirror the existing clear sites; the
     *    call-notification reset goes through [clearSipActiveCall]),
     *    and treat the engine as gone. The [EngineBinding] wrapper is
     *    invalidated implicitly because it compares against the
     *    coordinator-held engine reference (identity precedent:
     *    [requestSipEnd]); clearing the reference makes it drop
     *    callbacks. Binding must not be invalidated before shutdown
     *    returns true (see [EngineBinding] KDoc).
     * 4) If shutdown() returns false: abort disposal, keep engine and
     *    state intact, log a category-only refusal.
     *
     * Returns true only when the old engine was terminally closed and
     * coordinator state was cleared. No-op (returns false) when there
     * is no engine, so a second disposal/replacement can never
     * double-close harmfully; [SipEngine.shutdown] is itself idempotent.
     *
     * Single call site (grep-auditable): [ensureEngine], when an
     * engine-kind switch is actually decided and can be performed.
     * Future trigger (deferred):
     * - [SipForegroundService.onDestroy] replacement of [stopAllSip]
     * Explicitly excluded (per issue): background/onTaskRemoved,
     * account sync ([syncSipAccounts], [reconnectAllSip], [stopAllSip]),
     * and mere engine-selection reads ([ensureEngine] keeping current).
     *
     * #46 residual self-guard: disposal also refuses (returns false) while
     * a primary/secondary call is present or outgoing is pending, so the
     * property no longer depends solely on the ensureEngine gate.
     *
     * History asymmetry (documented decision): Linphone emits per-call ends
     * during shutdown (flag-last), so a disposed active call gets a history
     * row; Baresip close suppresses synchronous ends by design, so a call
     * active at disposal gets no history row. The self-guard makes disposal
     * under a live call unreachable from the only call site, so in practice
     * neither case arises; the asymmetry is recorded, not "fixed", because
     * synthesizing ends mid-shutdown risks coordinator re-entry.
     */
    @Synchronized
    fun disposeEngine(category: String): Boolean {
        val old = engine ?: return false
        val token = engineLogToken ?: "unknown"
        // #46 residual self-guard (defense in depth): the never-dispose-while-live
        // property previously lived solely in ensureEngine's canReplace gate.
        // Refuse here too so no future caller can dispose under a live call.
        if (_sipActiveCall.value != null || _sipSecondaryLeg.value != null ||
            pendingSipOutgoing.isBusy()
        ) {
            onSipLog("engine shutdown refused: call active or pending engine=$token category=$category")
            return false
        }
        // 1) Clear pending outgoing before shutdown so late callbacks cannot take it.
        pendingSipOutgoing.clear()

        // 2) Attempt terminal shutdown of the current instance.
        val closed = old.shutdown()
        if (!closed) {
            // Refusal: keep engine + state intact (coordinator must not replace a live engine).
            onSipLog("engine shutdown refused engine=$token category=$category")
            return false
        }

        // 3) Shutdown succeeded: detach and clear coordinator SIP state.
        //    Binding invalidation is implicit: EngineBinding compares against the
        //    coordinator-held engine reference; nulling it drops late callbacks.
        //    This happens only AFTER shutdown() returned true so final onCallEnded
        //    callbacks during shutdown were still forwarded.
        val activeCallId = _sipActiveCall.value?.callId
        engine = null
        engineLogToken = null
        _activeEngineKind.value = null
        lastEngineSwitchDecisionKey = null
        if (activeCallId != null) {
            clearSipActiveCall(activeCallId)
        } else {
            // No active call: still reset the incoming-UI marker defensively.
            incomingSipUiShownForCallId = null
        }
        // Ensure active call is cleared even if ownership guard prevented clear.
        _sipActiveCall.value = null
        // #46 residual: explicitly clear any secondary leg still present.
        // With the self-guard above this is reachable only when a leg
        // appears reentrantly during shutdown() (callbacks are still
        // forwarded until this point); it must not survive disposal
        // pointing at the dead engine.
        _sipSecondaryLeg.value?.let { secondary ->
            stopSipRecordingForCallEnd(secondary.callId)
            pendingHolds.drop(secondary.callId)
            _sipSecondaryLeg.value = null
        }
        sipConnections.clear()
        _accountStatuses.value = emptyMap()
        onSipLog("engine shutdown ok engine=$token category=$category")
        return true
    }

    // ---------------------------------------------------------------- SIP ConnectionService Callbacks

    internal fun onSipOutgoingConnectionCreated(
        requestId: String,
        createConnection: (SipDialRequest) -> VoipConnection
    ): VoipConnection? {
        val pending = pendingSipOutgoing.take(requestId) ?: return null
        val conn = createConnection(pending)
        startPendingSipCall(pending, conn)
        return conn
    }

    fun onSipTelecomOutgoingRejected(requestId: String) {
        val pending = pendingSipOutgoing.take(requestId) ?: return
        onSipLog("Telecom rejected self-managed SIP call, dialing strictly via the selected SIP engine")
        startPendingSipCall(pending, null)
    }

    private fun startPendingSipCall(request: SipDialRequest, conn: VoipConnection?): Boolean {
        val started = initiateSipOutgoing(
            conn,
            request.number,
            request.accountId,
            request.displayName,
            request.withVideo,
            request.asSecondaryLeg
        )
        if (!started) {
            if (request.asSecondaryLeg) {
                // Staging failed; preserve first leg (best-effort resume) and keep it separate.
                onSipLog("sip_merge_stage_failed reason=second_leg_start")
                mergeStagedPrimaryCallId = null
                _sipActiveCall.value?.let { runCatching { setSipHold(it.callId, false) } }
            }
            _lastCallError.value = StrictErrorState(message = appContext.getString(R.string.route_err_sip_engine))
        }
        return started
    }

    private fun initiateSipOutgoing(
        conn: VoipConnection?,
        number: String,
        accountId: String,
        displayName: String,
        withVideo: Boolean = false,
        asSecondaryLeg: Boolean = false
    ): Boolean {
        // #1178 dialing (second call creation) is a call-state change whose
        // Telecom mute re-deliveries must stay artefacts: drop any stale
        // genuine-unmute transition before the new call exists.
        telecomUnmuteOrigin = null
        markTelecomMuteArtefactEvent()
        // Telecom took its time: a quiet call may have come in since the dial.
        leaveQuietSipCallToDial()
        val activeSip = _sipActiveCall.value
        val busy = SipCallGuards.isBusyForIncoming(sipActiveExists = activeSip != null)
        val allowSecondLeg = asSecondaryLeg && busy && _sipSecondaryLeg.value == null && activeSip != null &&
            run {
                val primaryDesc = sipMergeDescriptor(activeSip)
                val account = sipAccountRepository.getAccount(accountId)
                val candidateDesc = MergeLegDescriptor(
                    transport = CallTransportType.SIP,
                    phase = CallPhase.CONNECTING,
                    accountId = accountId,
                    requiredEncryption = account?.mediaEncryption,
                    holdable = false
                )
                UnifiedCallActionPlanner.planMerge(primaryDesc, candidateDesc) == MergeAction.SIP_STAGE
            }
        if (busy && !allowSecondLeg) {
            conn?.markDisconnected(DisconnectCause.BUSY)
            return false
        }
        // STRICT: exact accountId lookup ONLY — zero fallback to any other account
        val lookedUp = sipAccountRepository.getAccount(accountId)
        val eng = ensureEngine()
        if (!SipCallGuards.accountUsableForOutgoing(lookedUp?.enabled) || eng == null) {
            conn?.markDisconnected(DisconnectCause.ERROR)
            return false
        }
        val account = lookedUp!!
        // Issue #532: audio-only providers (voip.ms) 488 video INVITEs —
        // never offer video there; the call goes out audio-first instead
        // of a guaranteed rejection + redial round-trip.
        // #750 Part B: the account's Video switch, read once at dial time. Off =
        // the INVITE offers audio only; the call itself still goes out.
        val canVideo = SipCallTransitions.videoAllowed(account.videoEnabled, withVideo) &&
            !SipCallTransitions.isAudioOnlyProviderDomain(account.domain) &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        updateEngineSilenceHangup(eng, dialing = number)
        // The same number test as routing, so no wider match can drop protection.
        val emergency = CallRouter.extractEmergencyCandidate(number)
            .let { it.isNotEmpty() && emergencyDetector.isEmergencyNumber(it) }
        val cfg = settingsRepository.current
        val onCreated: (String) -> Unit = { id ->
            // #833 item 2: INVITE start stamp for the timeout class wait duration.
            noteInviteStart(id)
            if (conn != null) {
                conn.sipCallId = id
                sipConnections[id] = conn
            }
            // #834: preload the caption model at dial time - the earliest legal
            // point for an outgoing call. Ringing (180) may never arrive before
            // the answer, and the model load takes seconds; starting it
            // only at connect is what ate the first ~13 s of the call.
            prepareCaptionPipeline(id)

            val outgoingInfo = UnifiedCallInfo(
                callId = id,
                transportType = CallTransportType.SIP,
                lineId = CallLineId.Sip(account.id),
                lineLabel = account.effectiveLabel,
                remoteNumber = number,
                remoteName = displayName,
                nameSource = CallerNameSource.UNKNOWN,
                isIncoming = false,
                phase = CallPhase.DIALING,
                audioRoute = eng.currentRoute(id) ?: AudioRoute.EARPIECE,
                availableRoutes = eng.availableRoutes(),
                availableCaptureRoutes = eng.availableCaptureRoutes(),
                detailBadge = account.transport.label,
                // #50: seed negotiated-unknown (NONE), never the desired
                // config; only an engine Forward overwrites this.
                mediaEncryption = SipMediaEncryption.NONE,
                signalingEncrypted = account.transport == SipTransport.TLS,
                isVideoCall = canVideo,
                localVideoEnabled = canVideo,
                // #750 Part B: pinned for the mid-call video gates and UI.
                videoEnabled = account.videoEnabled,
                canSwitchCamera = eng.canSwitchCamera(),
                engineCanHold = eng.canHold() // #57: capability pre-gate
            )
            if (asSecondaryLeg && _sipActiveCall.value != null && _sipSecondaryLeg.value == null) {
                _sipSecondaryLeg.value = outgoingInfo
                onSipLog("sip_merge_stage_started")
            } else {
                _sipActiveCall.value = outgoingInfo
                // #845 lab: a file-to-file call must not open a local
                // playback device. The SDK's own ringback is dropped by
                // use_files; the app's custom ringback MediaPlayer is here.
                // Same resolved-user normalization as the engine
                // (SipTarget), so tel:600 and sip:600@host match too.
                if (LabAudioRegistry.configFor(account.id) != null &&
                    LabAudioPolicy.isPbxEchoDialed(number, account.domain)
                ) {
                    Log.i(TAG, "lab_audio_ring_suppressed account=${account.id} where=ringback")
                } else {
                    CustomRingbackManager.startIfEnabled(appContext, settingsRepository)
                }
            }
            // #49 fix: record the outgoing INVITE pins once, keyed by callId.
            publishedSipCallPins[id] = outgoingInfo
            launchInCallActivity()
        }
        val key = if (emergency) {
            eng.makeEmergencyCall(
                account.id,
                number,
                canVideo,
                allowUnencrypted = cfg.emergencyAllowUnencrypted,
                allowPathSkip = cfg.emergencyAllowPathSkip,
                onCreated = onCreated
            )
        } else {
            eng.makeCall(account.id, number, canVideo, onCreated)
        }
        if (key == null) {
            conn?.markDisconnected(DisconnectCause.ERROR)
            return false
        }
        return true
    }

    fun acceptIncomingConnection(callId: String, conn: VoipConnection): Boolean {
        // #1178 a second incoming call is a call-state change whose Telecom
        // mute re-deliveries to the live call must stay artefacts.
        telecomUnmuteOrigin = null
        markTelecomMuteArtefactEvent()
        val current = _sipActiveCall.value
        val alreadyBound = sipConnections[callId]?.let { it !== conn } ?: false
        // #55: validate the LIVE engine call (not just the snapshot) and the
        // ended-key tombstone before attaching or allowing setRinging().
        val engineLive = callId !in endedSipCallKeys && engine?.isLiveIncomingCall(callId) == true
        if (!SipCallTransitions.canAttachIncoming(
                current = current,
                callId = callId,
                connectionCallId = conn.sipCallId,
                connectionAccountId = conn.accountId,
                connectionIsIncoming = conn.isIncoming,
                alreadyBound = alreadyBound,
                engineLive = engineLive
            )) {
            conn.markDisconnected(DisconnectCause.ERROR)
            return false
        }
        val existing = sipConnections.putIfAbsent(callId, conn)
        if (existing != null && existing !== conn) {
            conn.markDisconnected(DisconnectCause.ERROR)
            return false
        }
        return true
    }

    fun onSipIncomingConnectionCreated(callId: String, conn: VoipConnection) {
        acceptIncomingConnection(callId, conn)
    }

    internal fun ownsSipConnection(conn: VoipConnection): Boolean =
        sipConnections.ownsSipConnection(_sipActiveCall.value?.callId, conn.sipCallId, conn) ||
            sipConnections.ownsSipConnection(_sipSecondaryLeg.value?.callId, conn.sipCallId, conn)

    fun showSipIncomingCallUi(callId: String) {
        if (callId in endedSipCallKeys) return // #55: cancelled calls never reappear.
        val info = _sipActiveCall.value
        if (!SipCallTransitions.shouldShowIncomingUi(info, callId, incomingSipUiShownForCallId)) return
        incomingSipUiShownForCallId = callId
        SipForegroundService.showIncomingCallNotification(appContext, sipScamVerdictLive(info!!))
        if (info.ringsQuietly) return
        val isScreenOff =
            (appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive == false
        val isLocked =
            (appContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isDeviceLocked == true
        val canFsi = canUseFullScreenIntentCompat(appContext)
        // #1402: with notifications denied the notice cannot be the surface, so
        // ask for the direct launch regardless of lock/screen state; the
        // platform still decides whether the launch is allowed.
        val notificationsDenied = !org.evensteven.phone.ui.MainPermissionDecisions
            .areNotificationsEnabled(appContext)
        if (shouldLaunchDirectActivity(info!!.isIncoming, canFsi, isLocked, isScreenOff, notificationsDenied)) {
            launchInCallActivity()
        } else {
            Log.i(
                TAG,
                "fgs_launch_suppressed reason=${fsiLaunchSuppressionReason(isLocked, isScreenOff)} canFsi=$canFsi"
            )
        }
    }

    // ---------------------------------------------------------------- SIP Call Control

    /**
     * #844: Telecom asked the SIP connection of [callId] to silence its ringer:
     * the user (volume-down, system call UI), or our own request for a SIM call
     * that rings beside it.
     */
    fun onSipRingSilenced(callId: String?) {
        if (callId.isNullOrBlank()) return
        incomingRing.onPlatformSilenceRequested(
            RingSilenceEcho.Listener.SIP_CONNECTION,
            SIP_RING_OWNER_PREFIX + callId
        )
    }

    // #49/#706: single seam for the mid-call/answer audio-only verdict. Pinned
    // verdict wins (legacyDomain lambda never evaluated); only pin-null legacy
    // incoming/outgoing reads the live account domain. Pin-null has no INVITE
    // verdict to honour: outgoing placement already decides on live domain, so
    // a live check at mid-call toggle mirrors placement (account edited TO
    // voip.ms mid-call -> refuse; edited AWAY -> allow). Legacy incoming
    // pin-null keeps the same answer-time live-read semantics. This is the
    // ONLY repository-read path for this verdict (answer + both mid-call initiations).
    private fun videoInitiationIsAudioOnlyProvider(info: UnifiedCallInfo): Boolean =
        SipCallTransitions.answerIsAudioOnlyProvider(info) {
            (info.lineId as? CallLineId.Sip)?.accountId?.let { sipAccountRepository.getAccount(it)?.domain }
        }

    fun answerSipCall(callId: String, withVideo: Boolean = false) {
        // #1178 answering is exactly the call-state change whose Telecom mute
        // re-deliveries must stay artefacts: drop any stale genuine-unmute
        // transition before the answer is published or dispatched.
        telecomUnmuteOrigin = null
        markTelecomMuteArtefactEvent()
        val isSecondary = _sipSecondaryLeg.value?.callId == callId
        val info = (if (isSecondary) _sipSecondaryLeg.value else _sipActiveCall.value) ?: return
        // #55: never publish CONNECTING for an incoming call the engine no
        // longer holds live (remote cancelled / answered elsewhere but the
        // callback has not been processed into the snapshot yet).
        if (info.isIncoming && info.phase == CallPhase.INCOMING &&
            engine?.isLiveIncomingCall(callId) != true
        ) {
            incomingRing.declined(SIP_RING_OWNER_PREFIX + callId) // #844: nothing left to ring for.
            onSipLog("answer refused: incoming call no longer live")
            return
        }
        // #49: the INVITE-pinned verdict wins and the repository is never
        // read for it; only the legacy no-snapshot path reads the (possibly
        // edited) live account domain, exactly as before.
        // #750 Part B: switch off (pinned at INVITE) = answer with audio only.
        val canVideo = SipCallTransitions.videoAllowed(info.videoEnabled, withVideo) &&
            !videoInitiationIsAudioOnlyProvider(info) &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val updated = SipCallTransitions.answer(info, callId, canVideo) ?: return
        incomingRing.answered(SIP_RING_OWNER_PREFIX + callId) // #844: ends its ring before anything else.
        if (SipCallTransitions.shouldStopGlyphAfterCallEnds(
                callId, _sipActiveCall.value, _sipSecondaryLeg.value,
                cellularCallManager.snapshot.value.primary
            )) {
            glyphManager.stop()
        }
        if (isSecondary) {
            _sipSecondaryLeg.value = updated
        } else {
            _sipActiveCall.value = updated
            SipForegroundService.showOngoingCallNotification(appContext, updated)
        }
        sipConnections[callId]?.setActive()
        engine?.answer(callId, withVideo = canVideo)
        launchInCallActivity()
    }

    fun setSipVideoWindows(remoteView: Any?, previewView: Any?) {
        engine?.setVideoWindows(remoteView, previewView)
        shownPicture.attach(remoteView)
        // #489 T3: renderer texture updates are the only true frame evidence;
        // feed them to the watchdog while the stream is switched on (no surface ownership).
        evenStevenEventStream.attachRendererWindows(remote = remoteView, preview = previewView)
    }

    /**
     * #1582: rebind existing SIP video windows after the in-call UI was detached
     * by a NEW_TASK switch but the call (and local camera) is still active.
     * Does not clear/unbind; keeps current binding when no engine.
     */
    fun rebindSipVideoWindows() {
        engine?.rebindVideoWindows()
    }

    fun toggleSipVideo() {
        val info = _sipActiveCall.value ?: return
        // #49/#706/#532: honour the audio-only verdict before any toggle state/engine
        // call. Enabling only; disabling is never gated (and performs no repo read).
        // Refusal: state unchanged, no engine call, no seq begun, so a later genuine
        // rejection callback / videoToggles sequencing is untouched.
        // #750 Part B: the account's Video switch is honoured the same way.
        if (!info.localVideoEnabled && (!info.videoEnabled || videoInitiationIsAudioOnlyProvider(info))) {
            _lastCallError.value = StrictErrorState(message = appContext.getString(R.string.sip_video_not_available))
            onSipLog("sip_video_upgrade_rejected")
            return
        }
        val hasPermission =
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val result = SipCallTransitions.toggleVideo(info, hasPermission) ?: return
        val seq = videoToggles.begin(
            info.callId,
            capturedLocalVideo = info.localVideoEnabled,
            expectsVerdict = result.nextEnabled
        )
        engine?.setVideoEnabled(info.callId, result.nextEnabled)
        // #532: commit the optimistic snapshot only if no rejection callback
        // landed during the engine call (it invalidates the sequence and has
        // already applied the revert); overwriting it here re-claimed video.
        if (videoToggles.isCurrent(info.callId, seq)) {
            _sipActiveCall.value = SipCallTransitions.commitVideoChoice(_sipActiveCall.value, result.info)
            if (result.shouldUpgradeToSpeaker) {
                selectSipAudioRoute(AudioRoute.SPEAKER)
            }
        }
        videoToggles.commit(info.callId, seq)
        _sipActiveCall.value?.let { SipForegroundService.showOngoingCallNotification(appContext, it) }
    }

    /** Toggle the own-picture visibility in the UI only; video send path is untouched. */
    fun toggleSelfView() {
        val info = _sipActiveCall.value ?: return
        val nextVisible = !info.selfViewVisible
        val updated = info.copy(selfViewVisible = nextVisible)
        _sipActiveCall.value = updated
    }

    fun respondToRemoteVideoUpgrade(accept: Boolean) {
        val info = _sipActiveCall.value ?: return
        // #49/#706/#532: accepting a remote upgrade on an audio-only call would send
        // a doomed video re-INVITE (provider 488). accept==false (decline) is never
        // gated and performs no repo read. Refusal: no engine call, no seq begun.
        // Only the local offer flag is cleared so the in-call UI does not keep
        // prompting for an upgrade we just refused (the engine/remote pending
        // offer itself is untouched: no engine call means no consumeRejection
        // path exists here, and a later decline or genuine rejection callback
        // is unaffected).
        if (accept && videoInitiationIsAudioOnlyProvider(info)) {
            _lastCallError.value = StrictErrorState(message = appContext.getString(R.string.sip_video_not_available))
            onSipLog("sip_video_upgrade_rejected")
            _sipActiveCall.value = info.copy(incomingVideoOffer = false)
            return
        }
        val hasPermission =
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        // #750 Part B: with the switch off an accept is sent as a decline, so
        // the remote request is still answered and no video is ever sent.
        val accepted = SipCallTransitions.videoAllowed(info.videoEnabled, accept)
        val result = SipCallTransitions.respondToVideoUpgrade(info, accepted, hasPermission) ?: return
        val seq = videoToggles.begin(
            info.callId,
            capturedLocalVideo = info.localVideoEnabled,
            expectsVerdict = result.canAccept
        )
        engine?.respondToRemoteVideoUpgrade(info.callId, result.canAccept)
        // Same ordering guard as toggleSipVideo above.
        if (videoToggles.isCurrent(info.callId, seq)) {
            _sipActiveCall.value = SipCallTransitions.commitVideoChoice(_sipActiveCall.value, result.info)
            // #1211: an accepted remote upgrade claims the peer's picture
            // optimistically; the engine report stays authoritative once it
            // arrives (never downgrade it, only fill the pre-settle false).
            // Decline/denied keep exactly the previous behaviour.
            if (result.canAccept) {
                _sipActiveCall.value = SipCallTransitions.acceptRemotePicture(
                    _sipActiveCall.value, info.callId, result.info.remoteVideoEnabled
                ) ?: _sipActiveCall.value
                // #1211: the settled video chip may lag the accept (params
                // settle without a re-fired video-state callback on the
                // answering side), so apply it straight from stats when the
                // engine already negotiated it. Skipped when a synchronous
                // rejection invalidated the attempt (guard above). #754: never
                // overwrite a shown media-interrupted badge with the chip.
                val chip = engine?.getCallStats(info.callId)?.let { SipCallTransitions.settledVideoChip(it) }
                if (chip != null && !mediaInterruptedBadge.isShownFor(info.callId)) {
                    updateSipCallById(info.callId) { current ->
                        SipCallTransitions.applySettledVideoChip(current, info.callId, chip)
                    }
                }
            }
            if (result.shouldUpgradeToSpeaker) {
                selectSipAudioRoute(AudioRoute.SPEAKER)
            }
        }
        videoToggles.commit(info.callId, seq)
        _sipActiveCall.value?.let { SipForegroundService.showOngoingCallNotification(appContext, it) }
    }

    fun switchSipCamera() {
        // The camera is paused on hold; a flip there would restart it.
        if (_sipActiveCall.value?.isOnHold == true) return
        engine?.switchCamera()
        // The flip binds the preview again, which removes its frame counter.
        evenStevenEventStream.reattachRendererWindows()
    }

    fun verifyZrtpSas(verified: Boolean) {
        val info = _sipActiveCall.value ?: return
        engine?.verifyZrtpSas(info.callId, verified)
    }

    fun getSipCallStats(callId: String): SipCallStatsSnapshot? = engine?.getCallStats(callId)

    // ---- #754 media-inactivity watchdog ------------------------------------
    // One watchdog for the primary call: it samples engine stats every second
    // while media is expected and ends the call only when the peer has sent
    // neither RTP nor RTCP long enough for a CONFIRMED loss (an interruption
    // alone never hangs up: red-team §7.2 wants a recovery window). The policy
    // itself is pure (sip-api MediaHealthMonitor); this block only feeds it and
    // acts on the state. A held call is paused, never decided (media
    // legitimately stops on hold). An engine without RX evidence (baresip
    // today) reports UNSUPPORTED: no detection claim, never a fake ESTABLISHED.
    private var mediaWatchdogJob: Job? = null
    private var mediaWatchdogKey: String? = null
    private var mediaWatchdogPaused = false
    private var mediaWatchdogUnsupportedLogged = false
    private var mediaWatchdogUnsupportedSamples = 0
    private var mediaHealth = MediaHealthMonitor()
    private var silentMic = SilentMicWatch()
    private var mediaLastState = MediaHealthState.NOT_MONITORING
    // #1241 owner decision: ~30 s grace from a known local network loss before
    // the app ends a call (single timer per loss event; recovery cancels it).
    private val ownNetworkLossGrace = OwnNetworkLossGrace()

    // #819: same one-second tick, for the other side's picture.
    private val videoHealth = VideoHealthMonitor()
    private val shownPicture = ShownPictureProbe()
    private var mediaTicks = 0

    // Quality per call id. A tracker outlives switching to another call and is dropped
    // once the call's history row is written (or the call ends without a row).
    private val qualityStore = CallQualityStore()
    private val _callProblems = MutableStateFlow<List<CallProblem>>(emptyList())

    /** What is wrong with the current call right now, worst first. */
    val callProblems: StateFlow<List<CallProblem>> = _callProblems.asStateFlow()

    fun callQuality(callId: String): CallQualitySummary? = qualityStore.summary(callId)

    /** Remove and return the final summary (used when the history row is written). */
    private fun takeCallQuality(callId: String): CallQualitySummary? = qualityStore.remove(callId)

    private fun startMediaWatchdog(callKey: String) {
        if (mediaWatchdogKey == callKey && mediaWatchdogJob?.isActive == true) return
        stopMediaWatchdog()
        engine?.let { updateEngineSilenceHangup(it) }
        mediaWatchdogKey = callKey
        mediaWatchdogPaused = false
        mediaWatchdogUnsupportedLogged = false
        mediaWatchdogUnsupportedSamples = 0
        mediaHealth = MediaHealthMonitor()
        silentMic = SilentMicWatch()
        mediaLastState = MediaHealthState.NOT_MONITORING
        mediaHealth.start(SystemClock.elapsedRealtime())
        videoHealth.reset()
        mediaTicks = 0
        // Keep per-call tracker across call switches (do not reset it here).
        _callProblems.value = qualityStore.trackerFor(callKey).live()
        mediaWatchdogJob = scope.launch {
            while (isActive) {
                delay(MediaHealthMonitor.SAMPLE_INTERVAL_MS)
                if (!tickMediaWatchdog(callKey)) break
            }
        }
    }

    /** Returns false when the watchdog should stop. */
    private fun tickMediaWatchdog(callKey: String): Boolean {
        val info = sipCallById(callKey) ?: return false
        val nowMs = SystemClock.elapsedRealtime()
        val otherProblems = sampleOtherCall(callKey)
        if (!SipCallTransitions.mediaExpected(info)) {
            mediaHealth.pause()
            silentMic.pause()
            // #754 F8a: the interrupted badge must not stick through hold.
            if (mediaInterruptedBadge.isShownFor(callKey)) clearMediaInterruptedBadge(info)
            videoHealth.reset()
            _callProblems.value = otherProblems
            mediaWatchdogPaused = true
            return true
        }
        if (mediaWatchdogPaused) {
            mediaHealth.resume(nowMs)
            mediaWatchdogPaused = false
        }
        val snapshot = engine?.getCallStats(callKey)
        val sample = snapshot?.toMediaActivitySample()
        val state = mediaHealth.onSample(nowMs, sample)
        // #831 G1: one sampler line per tick through the existing MediaHealthMonitor
        // log surface (onSipLog, same gating as the sip_media_* state lines), plus
        // a DEBUG logcat mirror under EvenStevenSip: the ring alone evicts these
        // lines in ~60s, so coordinator logcat captures would miss them.
        val debugFigureLine = mediaHealth.onDebugSnapshot(snapshot).render()
        onSipLog(debugFigureLine)
        if (EvenStevenEvents.isGateEnabled()) Log.i("EvenStevenSip", debugFigureLine)
        checkCallQuality(nowMs, snapshot, info.isMuted)
        reopenSilentMicrophone(info, snapshot?.soundPacketsSent)
        // #1211: the settled video chip may never re-fire on the answering
        // side, so re-apply it from stats while the remote picture is claimed
        // but the badge still lacks the negotiated video codec. Remote off
        // (peer refused/stopped) keeps the engine's audio-only badge. #754:
        // while a media-interrupted badge is shown it wins — the codec label
        // comes back via the badge slot restore on recovery, not per tick.
        if (info.remoteVideoEnabled && !mediaInterruptedBadge.isShownFor(callKey)) {
            val chipNow = snapshot?.let { SipCallTransitions.settledVideoChip(it) }
            if (chipNow != null) {
                updateSipCallById(callKey) { current ->
                    SipCallTransitions.applySettledVideoChip(current, callKey, chipNow)
                }
            }
        }
        if (state != mediaLastState) {
            when (state) {
                MediaHealthState.MEDIA_INTERRUPTED -> {
                    onSipLog("sip_media_interrupted")
                    // #754: emergency calls stay exactly as on main (never
                    // ended by the app) — no new badge behaviour for them.
                    if (mayAppEndCall(info)) {
                        showMediaInterruptedBadge(info, mediaHealth.interruptedRtpOnly())
                    }
                }
                MediaHealthState.RECOVERY_IN_PROGRESS -> {
                    onSipLog("sip_media_recovering")
                    clearMediaInterruptedBadge(info)
                }
                MediaHealthState.ESTABLISHED -> clearMediaInterruptedBadge(info)
                MediaHealthState.CONFIRMED_CONNECTION_LOSS -> onSipLog("sip_media_lost")
                else -> {}
            }
            mediaLastState = state
        }
        // #1241 owner decision: when the phone knows its own network is gone,
        // the confirmed media absence may be the local loss rather than a dead
        // far end. Hold the loss-driven end inside the grace window (single
        // timer per loss event; duplicate losses neither restart nor extend
        // it); the confirmed state stays, so the end is owed at expiry or on
        // recovery, and recovery cancels the stale timer.
        if (state == MediaHealthState.CONFIRMED_CONNECTION_LOSS &&
            mayAppEndCall(info) &&
            ownNetworkLossGrace.holdsEnd(nowMs)
        ) {
            onSipLog("sip_media_lost_own_network_grace")
            return true
        }
        return when (state) {
            MediaHealthState.ESTABLISHED, MediaHealthState.MEDIA_INTERRUPTED,
            MediaHealthState.RECOVERY_IN_PROGRESS -> true
            MediaHealthState.INTENTIONALLY_INACTIVE, MediaHealthState.NOT_MONITORING -> false
            MediaHealthState.UNSUPPORTED -> {
                // Three strikes: a transient SDK null is not "no evidence
                // forever", but a permanently stats-less engine (baresip
                // today) must not be polled every second either.
                mediaWatchdogUnsupportedSamples++
                if (!mediaWatchdogUnsupportedLogged) {
                    mediaWatchdogUnsupportedLogged = true
                    onSipLog("sip_media_watchdog_unsupported")
                }
                mediaWatchdogUnsupportedSamples < 3
            }
            MediaHealthState.CONFIRMED_CONNECTION_LOSS -> {
                if (mayAppEndCall(info)) {
                    onSipMediaConnectionLost(info)
                    false
                } else {
                    onSipLog("sip_media_lost_call_kept")
                    mediaHealth = MediaHealthMonitor()
                    mediaHealth.start(nowMs)
                    true
                }
            }
        }
    }

    /**
     * #1564: a call answered right after Home was pressed starts without a microphone, because
     * Android gives it only to an app on screen. Open it once the call screen is there.
     * An emergency call is never put on hold, not even for a moment.
     */
    private fun reopenSilentMicrophone(info: UnifiedCallInfo, sent: Long?) {
        if (info.isMuted || !mayAppEndCall(info)) {
            silentMic.pause(sent)
            return
        }
        if (!silentMic.onTick(sent, microphoneAllowedNow())) return
        val result = engine?.reopenMicCapture(info.callId)
        onSipLog("sip_mic_silent reopen=${result?.javaClass?.simpleName}")
    }

    /** Permission given and the app on screen; its call service alone is not enough on Android 11. */
    private fun microphoneAllowedNow(): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) return false
        val process = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(process)
        return process.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    /**
     * #819: is the other side's picture moving, and how good is the call. A
     * change of state is logged at once, the figures every [QUALITY_LOG_TICKS].
     */
    private fun checkCallQuality(nowMs: Long, snapshot: SipCallStatsSnapshot?, muted: Boolean) {
        if (snapshot == null) return
        mediaTicks++
        val pictureOnScreen = snapshot.videoStream != null && shownPicture.attached
        // Every other second is enough to call a picture black, and halves the cost.
        val picture = if (pictureOnScreen && mediaTicks % 2 == 0) shownPicture.look() else null
        if (videoHealth.onSample(nowMs, pictureOnScreen, snapshot.videoStream, picture)) {
            logCallQuality(videoHealth.render())
        }
        val tracker = qualityStore.trackerFor(mediaWatchdogKey ?: return)
        tracker.onSample(snapshot, videoHealth.state, muted)
        _callProblems.value = tracker.live()
        if (mediaTicks % QUALITY_LOG_TICKS == 0) logCallQuality(snapshot.qualityLine())
    }

    /**
     * After a swap the user talks on the call that the watchdog does not watch.
     * Its quality is measured too; ending a dead call stays with the watchdog.
     * Returns what is wrong with it now.
     */
    private fun sampleOtherCall(watchedKey: String): List<CallProblem> {
        val other = SipCallTransitions.otherTalkingCall(watchedKey, _sipActiveCall.value, _sipSecondaryLeg.value)
            ?: return emptyList()
        val stats = engine?.getCallStats(other.callId) ?: return emptyList()
        val tracker = qualityStore.trackerFor(other.callId)
        tracker.onSample(stats, VideoHealthState.NOT_EXPECTED, other.isMuted)
        return tracker.live()
    }

    /** Same two places as the media sample line: the log on the phone, and logcat in debug mode. */
    private fun logCallQuality(line: String) {
        onSipLog(line)
        if (EvenStevenEvents.isGateEnabled()) Log.i("EvenStevenSip", line)
    }

    private fun mayAppEndCall(info: UnifiedCallInfo): Boolean =
        mayAppEndCall(info) { emergencyDetector.isEmergencyNumber(it) }

    /**
     * The engine has its own no-audio hangup. It is one setting for all calls,
     * so it stays off while any live call, or the one about to start
     * ([dialing]), must not be ended by the app.
     */
    private fun updateEngineSilenceHangup(eng: SipEngine, dialing: String? = null) {
        val live = listOfNotNull(_sipActiveCall.value, _sipSecondaryLeg.value)
        val dialingEmergency = dialing != null &&
            CallRouter.reachesEmergencyNumber(dialing) { emergencyDetector.isEmergencyNumber(it) }
        eng.setHangUpOnSilence(!dialingEmergency && live.all { mayAppEndCall(it) })
    }

    private fun onSipMediaConnectionLost(info: UnifiedCallInfo) {
        val lostText = appContext.getString(R.string.in_call_connection_lost)
        if (updateSipCallById(info.callId) { current ->
                SipCallTransitions.mediaLost(current, info.callId, lostText)
            }
        ) {
            _sipActiveCall.value?.let { SipForegroundService.showOngoingCallNotification(appContext, it) }
        }
        // Same toast surface the in-call screen uses for its notices: the
        // screen may finish on hangup, the toast still reaches the user.
        Toast.makeText(appContext, lostText, Toast.LENGTH_LONG).show()
        recordPendingBye(info)
        val accountId = (info.lineId as? CallLineId.Sip)?.accountId
        // #1227 F7: a stale REGISTERED snapshot is not proof of a live
        // transport (silent socket death outruns the status callback).
        // Only a fresh REGISTERED transition counts as alive; otherwise
        // the first hangup is deferred below (RFC 3261 section 12/15.1).
        val transportAlive = SipCallTransitions.transportCountsAlive(
            registeredNow = accountId != null &&
                _accountStatuses.value[accountId]?.state == RegistrationState.REGISTERED,
            answered = accountId?.let { _accountStatuses.value[it]?.answered == true } ?: false,
            lastRegisteredTransitionMs = accountId?.let { lastRegisteredTransitionMs[it] },
            nowMs = SystemClock.elapsedRealtime(),
        )
        if (transportAlive) {
            requestSipEnd(info.callId, DisconnectCause.ERROR, reasonText = lostText)
        } else {
            // #1227: transport is dead (registration already lost). Terminating
            // now releases the dialog locally and the BYE can never be resent
            // (measured: stack Released ~60ms after terminate on a dead socket,
            // far leg persisted). Finish locally now; the owed BYE goes out on
            // re-registration (or at the tracker deadline) via retryPendingByes.
            onSipLog("sip_bye_deferred_offline")
            // #1227 pt2: ask the server whether signalling still works; any
            // REGISTER answer after this moment proves it and sends the owed
            // BYE at once (see onRegistrationChanged proof path).
            accountId?.let { acct ->
                // Stamps BEFORE the send: a quick synchronous callback must
                // not be missed (#1227 review pt ordering).
                refreshProofRequestedAtMs[acct] = SystemClock.elapsedRealtime()
                refreshProofPending[acct] = true
                engine?.refreshRegistrations()
            }
            // #1227 pt2: stop capture/egress at once. The dialog survives in
            // the stack until the deferred BYE, so pause the engine call
            // locally now (best-effort; offline the hold re-INVITE cannot be
            // delivered, but the local pause stops transmission regardless).
            engine?.setHold(info.callId, true)
            // #1227 F2/pt3: the local pause stops this call's capture and
            // egress; no core-wide mute (core.setMicEnabled would silence a
            // second live call and the next call while the deferred call
            // lingers in the engine).
            // #1227 F1: stash the ending call's facts BEFORE the local
            // finish clears it, so the Recents row is still written exactly
            // once when the deferred BYE finally ends the dialog (or when
            // the tracker discharges without a callback).
            deferredEndHistory[info.callId] = sipCallById(info.callId) ?: info
            // #1227 F1: write the Recents row exactly once, here — the later
            // engine onCallEnded finds no active call (cleared below) and
            // would early-return without a row. The stash is consumed by
            // that late callback so nothing double-writes.
            writeDeferredEndHistoryRow(info.callId, lostText)
            finishSipEndLocally(info.callId, DisconnectCause.ERROR, lostText)
        }
    }

    private fun stopMediaWatchdog() {
        mediaWatchdogJob?.cancel()
        mediaWatchdogJob = null
        mediaWatchdogKey = null
        mediaWatchdogPaused = false
        mediaHealth.stop()
        // #754 F8a: never leak a dead call's saved badge into the next call.
        mediaInterruptedBadge.reset()
        videoHealth.reset()
        _callProblems.value = emptyList()
    }

    private fun stopCustomRingbackIfCellularIdle() {
        val cellPhase = cellularCallManager.snapshot.value.primary?.phase
        if (UnifiedCallActionPlanner.shouldStopCustomRingback(cellPhase)) {
            CustomRingbackManager.stop()
        }
    }

    fun declineSipCall(callId: String) {
        requestSipEnd(callId, DisconnectCause.REJECTED)
    }

    fun hangupSipCall(callId: String, platformEnd: Boolean = false) {
        requestSipEnd(callId, DisconnectCause.LOCAL, platformEnd = platformEnd)
    }

    // #1227: BYEs owed for calls the media watchdog ended while the network
    // was gone; retried once the account registers again (see PendingBye).
    private val pendingByes = PendingByeTracker()

    // #1227 F1: history snapshot of a locally finished call whose engine
    // callback has not arrived yet (deferred BYE). Consumed exactly once —
    // by the late onCallEnded, or by the tracker discharge paths — so the
    // Recents row is written even though the active call was already
    // cleared at local finish. ConcurrentHashMap: written on the watchdog
    // (Main) path, read on engine callback threads.
    private val deferredEndHistory = ConcurrentHashMap<String, UnifiedCallInfo>()

    // #1227 F7: last transition INTO REGISTERED per account (elapsedRealtime),
    // stamped in onRegistrationChanged; read at media-loss time. See
    // SipCallTransitions.transportCountsAlive.
    private val lastRegisteredTransitionMs = ConcurrentHashMap<String, Long>()

    // #1227 pt2: refresh-proof bookkeeping. A stale REGISTERED snapshot is
    // not proof; after asking the server (refreshRegistrations) any REGISTER
    // answer received after the request moment proves signalling alive.
    private val refreshProofRequestedAtMs = ConcurrentHashMap<String, Long>()
    private val refreshProofPending = ConcurrentHashMap<String, Boolean>()

    private val sipEnds = SipEndRequests { check ->
        scope.launch {
            delay(5_000L)
            check()
        }
    }

    // #833 svc-e job 2 items 1-2: provisional observations per outgoing SIP
    // callKey. onCallRinging(false) = 180 Ringing, onCallRinging(true) = early
    // media 183; 100 Trying alone emits no app-side callback, so absence is
    // honest "no ringing/early-media observed". inviteStartAtMs stamps the
    // INVITE send at makeCall (onCreated lambda). Small bounded map, cleaned
    // on end. Raw SIP text is never logged from these records.
    private data class ProvisionalTracking(
        var ringing180: Boolean = false,
        var earlyMedia183: Boolean = false,
        val provisionalCodes: MutableList<Int> = mutableListOf(),
        var firstProvisionalAtMs: Long = 0L,
        var inviteStartAtMs: Long = 0L,
    )

    private val sipProvisional = mutableMapOf<String, ProvisionalTracking>()

    // #833 Shri decision 27 Dec: end an unanswered internet (SIP) call itself,
    // 90 s after ringing started (see [RINGBACK_TIMER_MILLIS_INT]).
    // Internet SIP calls only: SIM calls stay with Android and the carrier.
    // Start at ringing (180 Ringing, RFC 3261 section 21.1 1xx provisional),
    // NOT when the user taps Call. End with a normal CANCEL (RFC 3261 section
    // 9.1: CANCEL cancels a pending INVITE before any final response; it MUST
    // NOT be sent once the call is answered - the fire re-check below never
    // cuts an answered call). Early media (183 with audio) is never cut off:
    // RFC 3261 section 13.2.1 lets far-end media flow before the answer, so the
    // safest handling for early media - and for a 180 that comes with audio -
    // is to stand down and let the call play out.
    private data class RingingLimit(
        val callId: String,
        val startedAtMs: Long,
    )

    private val ringingLimits = mutableMapOf<String, RingingLimit>()
    private val ringingLimitJobs = mutableMapOf<String, Job>()
    // #833 90s no-answer: callKeys the ringing limit actually ended (conn==null
    // carry chains read the flag from here; the connection flag covers the rest).
    private val firedRingingLimitKeys = FiredRingingLimitKeys()

    private fun armRingingLimit(callId: String) {
        if (ringingLimits.containsKey(callId) || ringingLimitJobs.containsKey(callId)) return
        val info = _sipActiveCall.value?.takeIf { it.callId == callId } ?: _sipSecondaryLeg.value?.takeIf { it.callId == callId } ?: return
        if (info.isIncoming) return // incoming calls never get the outgoing ringing limit
        if (info.earlyMediaFlowing) return // already playing early media: never start on early media alone
        val started = SystemClock.elapsedRealtime()
        ringingLimits[callId] = RingingLimit(callId, started)
        val job = scope.launch {
            val wait = RINGBACK_TIMER_MILLIS_INT - (SystemClock.elapsedRealtime() - started)
            if (wait > 0L) delay(wait)
            fireRingingLimit(callId)
        }
        ringingLimitJobs[callId] = job
    }

    private fun earlyMediaStandDown(callId: String) {
        // Do not cut off a call already playing early media (183 with audio),
        // and a 180 that comes with audio gets the same safest handling: stand
        // down so far-end media keeps flowing (RFC 3261 section 13.2.1).
        ringingLimits.remove(callId)
        ringingLimitJobs.remove(callId)?.cancel()
    }

    private fun standDownRingingLimit(callId: String) {
        ringingLimits.remove(callId)
        ringingLimitJobs.remove(callId)?.cancel()
    }

    private fun fireRingingLimit(callId: String) {
        ringingLimits.remove(callId) ?: return
        ringingLimitJobs.remove(callId)
        val info = _sipActiveCall.value?.takeIf { it.callId == callId }
            ?: _sipSecondaryLeg.value?.takeIf { it.callId == callId } ?: return
        // Never cut an answered call: an answer (even one racing the limit)
        // moves the call to ACTIVE/ON_HOLD and the watchdog stands down.
        if (!shouldFireRingingLimit(
                isIncoming = info.isIncoming,
                connectedAtMs = info.connectedAtMs,
                phase = info.phase,
                earlyMediaFlowing = info.earlyMediaFlowing,
            )
        ) return
        // The app itself ends the unanswered internet call: normal CANCEL once.
        sipConnections[callId]?.appRangLimitEnded = true
        firedRingingLimitKeys.add(callId)
        if (!requestSipEnd(callId, DisconnectCause.LOCAL)) {
            sipConnections[callId]?.appRangLimitEnded = false
            firedRingingLimitKeys.remove(callId)
        }
    }

    private fun trimProvisional() {
        while (sipProvisional.size > 64) sipProvisional.remove(sipProvisional.keys.firstOrNull())
    }

    private fun noteInviteStart(callKey: String) {
        val t = sipProvisional.getOrPut(callKey) { ProvisionalTracking() }
        if (t.inviteStartAtMs == 0L) t.inviteStartAtMs = SystemClock.elapsedRealtime()
        trimProvisional()
    }

    private fun noteProvisional(callKey: String, earlyMedia: Boolean) {
        val t = sipProvisional.getOrPut(callKey) { ProvisionalTracking() }
        val code = if (earlyMedia) 183 else 180
        if (earlyMedia) t.earlyMedia183 = true else t.ringing180 = true
        if (!t.provisionalCodes.contains(code)) t.provisionalCodes.add(code)
        if (t.firstProvisionalAtMs == 0L) t.firstProvisionalAtMs = SystemClock.elapsedRealtime()
        trimProvisional()
        // #833 fast-refusal capture: the connection learns the ringing evidence while it
        // rings so the refusal-end chain carries it even after the map entry is gone.
        sipConnections[callKey]?.let { c ->
            c.appRingingCodes = t.provisionalCodes.toList()
            c.appFarSideRang = t.ringing180 || t.earlyMedia183
        }
    }

    private fun clearProvisional(callKey: String) {
        sipProvisional.remove(callKey)
    }

    /**
     * Local (UI/Telecom) finish of a SIP end: ringback/glyph cleanup and
     * markDisconnected. Extracted from [requestSipEnd] so the #1227
     * media-loss path can finish locally now while deferring the engine
     * hangup (BYE) until the transport is back (RFC 3261 section 15.1:
     * a BYE sent into a dead socket is lost with the transaction).
     */
    private fun finishSipEndLocally(callId: String, cause: Int, reasonText: String?) {
        // #55: ringback cleanup is cellular-idle-gated internally and
        // safe for either leg; glyph stops only when no other leg rings.
        stopCustomRingbackIfCellularIdle()
        if (SipCallTransitions.shouldStopGlyphAfterCallEnds(
                callId, _sipActiveCall.value, _sipSecondaryLeg.value,
                cellularCallManager.snapshot.value.primary
            )) {
            glyphManager.stop()
        }
        // Bound label/text to 120 chars (SipCallTransitions.boundedSipText)
        // so markDisconnected never stores unbounded free text; blank
        // collapses to null so the single-arg DisconnectCause path is
        // unchanged when reasonText is null/blank.
        val bounded = SipCallTransitions.boundedSipText(reasonText.orEmpty())
        val boundedText = bounded.takeIf { it.isNotBlank() }
        sipConnections.remove(callId)?.markDisconnected(
            cause = cause,
            label = boundedText,
            description = boundedText,
            reason = boundedText,
        )
        clearSipActiveCall(callId)
    }

    /**
     * #1227 F1: history row for a call finished locally while the BYE was
     * deferred (offline media-loss end). classifyEnded with mediaLost=true,
     * cause ERROR and the connection-lost text so the row says FAILED with
     * the honest reason; the later engine callback finds no active call and
     * must not double-write (the stash is consumed there instead).
     */
    private fun writeDeferredEndHistoryRow(callId: String, lostText: String) {
        val snap = deferredEndHistory[callId] ?: return
        val nowMs = System.currentTimeMillis()
        val ended = SipCallTransitions.classifyEnded(
            snap,
            nowMs,
            SipCallTransitions.EndedCause.OTHER,
            elapsedEndMs = SystemClock.elapsedRealtime(),
            endReason = SipEndReason.parse(""),
            locallyEnded = true,
            disconnectCause = DisconnectCause.ERROR,
            mediaLost = true,
            localReasonText = lostText,
        )
        val accountId = (snap.lineId as? CallLineId.Sip)?.accountId.orEmpty()
        callLogRepository.addSipCallRecord(
            remoteNumber = snap.remoteNumber,
            remoteName = snap.remoteName,
            accountId = accountId,
            accountLabel = snap.lineLabel,
            direction = ended.direction,
            timestampMs = nowMs,
            durationSec = ended.durationSec,
            nameSource = snap.nameSource,
            causeJson = failureSnapshotJson(ended.failureFields, ended.failureVerbatim),
        )
        // Consume: a late onCallEnded for this key no-ops on the stash.
        deferredEndHistory.remove(callId)
    }

    private fun requestSipEnd(
        callId: String,
        cause: Int,
        reasonText: String? = null,
        // #833 R2: true when the end is platform/Telecom-caused (not our own
        // hangup), so onCallEnded does not suppress the no-final timeout class
        // as locallyEnded or mediaLost.
        platformEnd: Boolean = false,
    ): Boolean {
        // #833 90s no-answer: the user can tap End at any time - any app end
        // request stands the ringing limit down so the watchdog never sends a
        // second end.
        standDownRingingLimit(callId)
        val owner = engine ?: return false
        // #844: a decline/hangup of a ringing INVITE stops the ring at once;
        // waiting for the engine's end callback would keep it ringing.
        incomingRing.declined(SIP_RING_OWNER_PREFIX + callId)
        val connection = sipConnections[callId]
        return sipEnds.request(
            callId, cause,
            ownsCall = {
                val activeId = _sipActiveCall.value?.callId
                val secondaryId = _sipSecondaryLeg.value?.callId
                engine === owner && (activeId == callId || secondaryId == callId) &&
                    sipConnections[callId] === connection
            },
            hasCall = { owner.hasCall(callId) },
            reconcile = { owner.reconcileEnd(callId) },
            send = {
                if (cause == DisconnectCause.REJECTED) owner.decline(callId) else owner.hangup(callId)
            },
            finish = {
                // A local finish with no onCallEnded (send accepted, call already
                // gone) would never consume the watchdog marker: drop it here.
                firedRingingLimitKeys.remove(callId)
                finishSipEndLocally(callId, cause, reasonText)
            },
            reasonText = reasonText,
            platformEnd = platformEnd,
        )
    }

    /** #833 R2: true while an end request is in flight; the VoipConnection disconnect path uses it to tell an app hangup from a platform disconnect. */
    fun hasPendingEnd(callId: String): Boolean = sipEnds.hasPending(callId)

    /**
     * #1178 ack oracle: Telecom's live muted state as the bound default-dialer
     * InCallService reports it (InCallService.getCallAudioState — deprecated in
     * API 34, but still the live framework truth at query time; the API 34+
     * replacement onMuteStateChanged feeds the callback-side ack writers).
     * CellularCallManager.isMuted was rejected as oracle: it is private, its own
     * snapshot KDoc (:191-197) says it is NOT framework truth until the first
     * onAudioStateChanged callback arrives, and toggleMute flips it
     * optimistically before any echo (:838) — a false ack.
     */
    @Suppress("DEPRECATION")
    private fun telecomOracleMuted(): Boolean =
        EvenStevenApp.instance.cellularCallManager.inCallService?.callAudioState?.isMuted == true

    /**
     * #1178 Telecom muted=true true-echo off the bound InCallService (API 34+
     * InCallService.onMuteStateChanged, routed through CellularCallManager's
     * stale-binding guard). Marks the active SIP connection's Telecom ack so
     * the mute push is established; Telecom mute is service-wide, and the
     * primary SIP leg is the one whose mute the reverse sync pushed. False
     * echoes are never forwarded here (Telecom's own unmute state reaches the
     * connection-side callbacks; revoking an ack is the genuine-unmute reset).
     */
    fun onInCallServiceMuteEcho() {
        telecomUnmuteOrigin = null
        // #1178-cand2: a true echo is never our cellular unmute push's echo;
        // disarm the armed push so the flag cannot eat a later genuine flip.
        cellularUnmutePushArmed = false
        val id = _sipActiveCall.value?.callId ?: return
        sipConnections[id]?.recordTelecomMutedAck()
    }

    /**
     * #1178 genuine-unmute origin stamp (#1178-cand2 per-leg scoping): set only
     * while Telecom's service-wide muted state actually transitioned true -> false
     * off the bound InCallService (InCallService.onMuteStateChanged(false), API 34+,
     * or the deprecated onCallAudioStateChanged snapshot flip), stale-binding-guarded.
     * Telecom re-delivers its mute state to connection callbacks on call-state changes
     * (hold/resume/second-call creation/route change) WITHOUT any true->false
     * transition; those re-deliveries are artefacts and must never unmute an
     * in-app-muted call even when the connection's Telecom ack
     * ([VoipConnection.telecomAckedMuted]) still reads true. The stamp may bless
     * only the SIP leg named by [TelecomUnmuteOrigin.callId], within
     * [AnswerFlipCooldown.WINDOW_MS] of [TelecomUnmuteOrigin.atMs]; a flip that
     * unmuted a different leg stamps a non-matching callId and can never bless
     * this leg's deliveries. Consumed by the primary SIP leg's next Telecom mute
     * forward (one-shot); cleared on every app mute toggle, true echo,
     * hold/resume entry and dial so a stale stamp can never bless a later artefact.
     */
    private var telecomUnmuteOrigin: TelecomUnmuteOrigin? = null

    /**
     * #1178-cand2 per-leg origin stamp: the service-wide true->false flip's
     * blessing is scoped to [callId] (the SIP primary leg at set time; null
     * never matches any SIP delivery) within [AnswerFlipCooldown.WINDOW_MS] of
     * [atMs] (mono clock, same domain as the artefact windows).
     */
    private data class TelecomUnmuteOrigin(val callId: String?, val atMs: Long)

    /**
     * #1178-cand2: armed while a cellular toggle's unmute push is in flight
     * (coordinator [toggleMute] CELLULAR entry). The honored push's Telecom
     * echo is app-origin on a different leg: [onInCallServiceUnmuteEcho]
     * stamps null while armed so cellular-origin flips cannot bless SIP.
     * Disarmed by the first mute-state echo of either direction (one-shot).
     */
    private var cellularUnmutePushArmed: Boolean = false

    /**
     * #599: true while the current muted state originated from Telecom
     * itself (headset/car/system mute applied via
     * [onSipTelecomMuteUpdated]), false for app-toggle mutes. On SIP-only
     * calls the bound InCallService never connects, so the genuine-
     * transition stamp above can never be set there; the artefact-window
     * verdict in [SipCallTransitions.shouldApplyTelecomUnmute] uses this
     * origin plus the ack to decide trust instead.
     */
    private var sipMuteOriginTelecom: Boolean = false

    /**
     * #599: elapsedRealtime stamp of the last artefact-causing event
     * (hold/resume entry, dial, second-call accept, answer, route
     * dispatch). Telecom re-delivers its mute state at exactly those
     * moments; a false inside the window is an artefact, outside it a
     * genuine unmute still needs ack or Telecom origin (see above).
     */
    private var lastTelecomMuteArtefactAtMs: Long? = null

    /**
     * #1230: call ids of the muted SIP primary when the SIM call rang in.
     * The answer flip's service-wide true->false echo blesses the
     * genuine-unmute marker, but the SIP connection's Telecom false
     * delivery consumes that blessing (and applies the unmute) before the
     * platform ringing->answered transition callback reaches the funnel,
     * so the marker alone cannot arm the re-assert. The ring-time snapshot
     * remembers whose mute the user still owns when the SIM call is
     * answered outside the app funnel. Seeded at ring time (the pause
     * callback and the quiet-independent [onSimRingMuteSeed]) and consumed
     * by the funnel exactly like the muted-since-ring latch.
     */
    private var simRingMutedSipCallIds: Set<String> = emptySet()

    /**
     * #1230 gap A: call ids muted since the SIM call rang in — the ring-time
     * snapshot ([simRingMutedSipCallIds]) plus every mute=true applied to the
     * SIP primary while the SIM call still rings or is unanswered. The answer
     * flip's artefact false can consume the blessing and apply the unmute
     * before the platform transition callback reaches the funnel, leaving
     * isMuted=false, flipBlessed=false and an empty ring snapshot; the latch
     * still remembers whose mute the user owned during the ring. Seeded at
     * ring snapshot time with the snapshot ids and on every mute=true apply
     * while [cellularCallManager.simCallRingingOrUnanswered]; consumed by the
     * funnel exactly like the snapshot.
     */
    private var mutedSinceRingSipCallIds: Set<String> = emptySet()

    /** #1230: elapsedRealtime of the last applied genuine unmute off a muted SIP call, per call id. */
    private val sipLastUnmuteApplyAtMs = HashMap<String, Long>()

    private fun markTelecomMuteArtefactEvent() {
        lastTelecomMuteArtefactAtMs = SystemClock.elapsedRealtime()
    }

    /** #1230 gap A: widen the muted-since-ring latch with [ids] (set union). */
    private fun seedMutedSinceRingLatch(ids: Set<String>) {
        mutedSinceRingSipCallIds = mutedSinceRingSipCallIds + ids
    }

    /** #1230: drop every ring-time mute arm (snapshot + muted-since-ring latch). */
    private fun clearSimRingMuteArms() {
        simRingMutedSipCallIds = emptySet()
        mutedSinceRingSipCallIds = emptySet()
    }

    /**
     * #1230 D2: engine-global mic truth sync — every live SIP slot's mute copy
     * follows [isMuted] (the applied front state). The engines mute the
     * microphone for all calls (#1064/#1238), so no slot may keep a stale copy
     * beside a toggled front; promotion already mirrors it. Idempotent.
     */
    private fun syncSipSlotMuteCopies(isMuted: Boolean) {
        val secondary = _sipSecondaryLeg.value ?: return
        if (secondary.isMuted == isMuted) return
        _sipSecondaryLeg.value = secondary.copy(isMuted = isMuted)
    }

    /**
     * #1230 D1: a Telecom mute re-push was deferred while a SIM call was
     * answered/active (service-wide push would mute the SIM leg). Flushed when
     * the SIM call ends and the gate reopens; the suppressed re-push seam
     * itself resumes on the next Telecom delivery either way.
     */
    private var deferredTelecomRepush: Boolean = false

    private fun deferTelecomRepush() {
        deferredTelecomRepush = true
    }

    private fun flushDeferredTelecomRepush() {
        if (!deferredTelecomRepush) return
        deferredTelecomRepush = false
        val info = _sipActiveCall.value ?: return
        val connection = sipConnections[info.callId] ?: return
        // #1230 fresh review @f073475f BLOCKER: the deferred direction must
        // survive the flush — a toggle-OFF while the gate was closed defers
        // unmute=false, and the old hardcoded setMuted(true) + unmuted early-
        // return dropped it forever (Telecom mute=true standing beside unmuted
        // SIP). Deliver the front's current direction (info.isMuted) instead:
        // app-muted front re-pushes true (re-establish mute=true), unmuted
        // front pushes false (the deferred unmute reaches Telecom at SIM-end).
        val muted = info.isMuted
        val pushAccepted = connection.setMuted(muted) == true
        // ack rule true-only: only a muted=true push re-arms the mute=true ack
        // (toggle parity); a muted=false push leaves the ack as applySipMute
        // reset it (false), never a blind true.
        connection.telecomAckedMuted =
            if (muted) pushAccepted && telecomOracleMuted() else false
    }

    fun onInCallServiceUnmuteEcho() {
        // #1178-cell answer-cooldown: while the cellular answer's platform-flip
        // window is open this false echo is Telecom's answer-time mute(false)
        // policy flip (or a genuine unmute racing it) — never an origin the
        // answer's artefact re-deliveries may consume. The marker stays down
        // for the window; after it closes (settled or expired) the echo marks
        // the genuine transition exactly as before.
        if (AnswerFlipCooldown.echoArtefact()) return
        // #1178-cand2 per-leg origin: the flip may bless only the SIP primary
        // leg at set time, so stamp exactly that leg's callId. An echo of our
        // own cellular unmute push unmuted a different (cellular) leg: stamp
        // null, which never matches any SIP callId — cellular-origin flips
        // cannot bless SIP because the app owns that unmute on its own leg and
        // blessing another leg would unmute a call the user did not unmute.
        val ownCellularPush = cellularUnmutePushArmed
        cellularUnmutePushArmed = false
        val blessCallId = if (ownCellularPush) null else _sipActiveCall.value?.callId
        telecomUnmuteOrigin = TelecomUnmuteOrigin(
            callId = blessCallId,
            atMs = SystemClock.elapsedRealtime()
        )
    }

    private fun toggleSipMute() {
        val info = _sipActiveCall.value ?: return
        // #1178 an app toggle re-arms mute state from the UI: any pending
        // genuine-unmute transition belongs to the toggle's own echo, not to a
        // later artefact.
        telecomUnmuteOrigin = null
        // #599: an app toggle is app-origin mute state by definition.
        sipMuteOriginTelecom = false
        val next = !info.isMuted
        applySipMute(next)
        // #599 reverse sync: push the UI-originated mute into Telecom so the
        // system/headset UI state agrees with engine + in-call UI. Telecom's
        // echo of an honored request lands back on onSipTelecomMuteUpdated;
        // while already equal it no-ops (no toggle loop), and while our
        // mute=true is unacked a Telecom false echo is suppressed instead of
        // forward-unmuting (#1178 acked semantics).
        // #1178: record the push result on the connection. A muted=true push
        // counts as acked only when Telecom accepted it AND already reports
        // muted=true (ack oracle); otherwise the connection stays unacked and
        // Telecom false re-deliveries cannot forward-unmute it. A muted=false
        // push that Telecom already reflects clears the mute=true ack
        // (applySipMute reset it first); a refused push leaves unacked.
        // #1230 D1-channel (independent review @87f1fb183): while a cellular
        // call is answered/active the reverse-sync push would service-wide
        // mute the answered SIM leg (VoipConnection.setMuted(true) ->
        // InCallService.setMuted) — the same invariant as the funnel/handler
        // seams. Gate it through decideMuteReassert: armed-leg semantics here
        // are the toggle itself (next is our own mute request; the leg is
        // primary by construction), userUnmutedLongBefore false (we just
        // applied it), simCallActive closes the gate -> LOCAL_APPLY already
        // happened above (applySipMute next), so defer the Telecom push
        // instead of pushing service-wide now; the deferred flush and the
        // re-opened seam re-push when the SIM call ends / next delivery.
        val simActive = cellularCallManager.simCallAnsweredOrActive()
        val action = SipCallTransitions.decideMuteReassert(
            legIsPrimary = true,
            armed = true,
            userUnmutedLongBefore = false,
            simCallActive = simActive,
        )
        if (action == SipCallTransitions.MuteReassertAction.TELECOM_PUSH) {
            val pushAccepted = sipConnections[info.callId]?.setMuted(next) == true
            sipConnections[info.callId]?.let { connection ->
                connection.telecomAckedMuted = pushAccepted && telecomOracleMuted()
            }
        } else {
            // gate closed: LOCAL_APPLY/NONE — keep Telecom ack bookkeeping
            // consistent with the deferred flush (never a blind ack here).
            sipConnections[info.callId]?.let { connection ->
                connection.telecomAckedMuted = connection.telecomAckedMuted && !next
            }
            deferTelecomRepush()
        }

    }

    /**
     * Applies an explicit SIP mute state (#599). Publishes before the
     * engine call (same ordering as the route F1 precedent) so a
     * synchronous engine callback never reads stale mute state.
     * Idempotent: the setMute transition no-ops when already equal, so an
     * echo of our own setMuted cannot re-apply or re-drive the engine; a
     * Telecom false echo that would forward-unmute a muted call while our
     * mute=true is unacked never reaches here (#1178 seam suppression).
     * A genuine unmute applied here (muted=false off a muted call) resets
     * the connection's Telecom mute ack: Telecom false has revoked our
     * muted=true ack, so a later re-mute re-establishes it through the push.
     * There is no Connection.setMuted API to push back into Telecom
     * (javap android-35/36: only onMuteStateChanged callback); the
     * reverse sync push therefore lives in toggleSipMute via
     * VoipConnection.setMuted (bound InCallService mute request, the
     * cellular toggle's push). Telecom-originated applies are not pushed:
     * Telecom is already the source of that state.
     */
    private fun applySipMute(muted: Boolean) {
        applySipMute(muted, reapplyEngineEvenWhenEqual = false)
    }

    private fun applySipMute(muted: Boolean, reapplyEngineEvenWhenEqual: Boolean) {
        val info = _sipActiveCall.value ?: return
        // #1249 interop reopen re-apply: equal by nature (the call's mute state
        // did not change), so applySipMute's equal no-op must not skip the reopen's
        // engine re-drive — the capture re-init may reset the engine's mute
        // bookkeeping, and a muted user would be heard again. The discipline that
        // must survive a reopen re-apply still fires idempotently here (latch arm
        // while a SIM call rings, D2 slot-copy sync); a transition arms/stamps/
        // syncs in the body below.
        if (reapplyEngineEvenWhenEqual && info.isMuted == muted) {
            if (muted && cellularCallManager.simCallRingingOrUnanswered()) {
                mutedSinceRingSipCallIds = mutedSinceRingSipCallIds + info.callId
            }
            syncSipSlotMuteCopies(muted)
            engine?.setMute(muted)
            return
        }
        val updated = SipCallTransitions.setMute(info, muted) ?: return
        _sipActiveCall.value = updated
        // #1178 genuine unmute applied off a muted call: our Telecom mute=true
        // ack no longer holds for this connection. (Equal echoes never reach
        // here — onSipTelecomMuteUpdated's equal guard returns first — so this
        // reset fires exactly on the true->false transition.)
        if (!muted && info.isMuted) sipConnections[updated.callId]?.telecomAckedMuted = false
        // #834 mute privacy gate (K3 ordering): on MUTE close the queue gate
        // FIRST, then the engine/capture gate - anything drained in between is
        // classified muted and dropped. On UNMUTE open the queue gate LAST:
        // the engine has already re-enabled capture, and the drainer discards
        // its pre-gate backlog before forwarding.
        val pipeline = captionPipelines[updated.callId]
        if (muted) {
            pipeline?.setNearMuted(true)
            engine?.setMute(updated.isMuted)
        } else {
            engine?.setMute(updated.isMuted)
            pipeline?.setNearMuted(false)
        }
        // #1230 gap A: a mute=true applied to the SIP primary while a SIM call
        // still rings or is unanswered arms the muted-since-ring latch even when
        // the mute landed after the ring snapshot. Both seeding origins funnel
        // through here — the app toggle's true-apply (toggleSipMute ->
        // applySipMute(true)) and a Telecom-originated true-apply
        // (onSipTelecomMuteUpdated muted=true -> applySipMute(true)); equal
        // echoes return at the transition guard above, so only a real
        // muted->true transition arms.
        if (muted && cellularCallManager.simCallRingingOrUnanswered()) {
            mutedSinceRingSipCallIds = mutedSinceRingSipCallIds + updated.callId
        }
        // #1230 gap C: every genuine unmute applied off a muted SIP call is
        // stamped at this single apply site whatever its origin — app toggle
        // unmute (toggleSipMute -> applySipMute(false)), Telecom-originated
        // unmute and the artefact-window unmute (onSipTelecomMuteUpdated ->
        // applySipMute(muted)) — replacing the former Telecom-only record at
        // the handler's apply site. The funnel's userUnmutedLongBefore
        // exclusion then protects a genuine app unmute that landed well
        // before the SIM answer (outside the answer window a racing unmute is
        // dropped fail-safe and the user re-toggles). The transition guard
        // above means muted=false only reaches here off a muted call.
        if (!muted && info.isMuted) sipLastUnmuteApplyAtMs[updated.callId] = SystemClock.elapsedRealtime()
        // #1230 D2 sync: engine-global mic truth (#1064/#1238 — the engines
        // mute the microphone for all calls), so every live slot's copy follows
        // the applied front state; promotion already mirrors it
        // (maybePromoteSecondary copies primary.isMuted onto the promoted front).
        // A stale secondary copy armed the funnel's per-leg isMuted arm and
        // wrongly re-asserted after a front unmute; syncing removes the stale
        // arm at its source. The local re-assert path must not fake Telecom's
        // ack: telecomAckedMuted is untouched here.
        syncSipSlotMuteCopies(updated.isMuted)
        // #1230 D2 stamp sync: the genuine unmute just applied is
        // engine-global — it unmuted every live leg's microphone, the
        // secondary's included — so the funnel's per-leg exclusion
        // (userUnmutedLongBefore reads the leg's own sipLastUnmuteApplyAtMs
        // entry) must see it for the secondary leg too, or a snapshot-armed
        // secondary would re-assert a mute the user already lifted.
        if (!muted && info.isMuted) {
            val unmuteNow = SystemClock.elapsedRealtime()
            _sipSecondaryLeg.value
                ?.takeIf { it.callId != updated.callId }
                ?.callId
                ?.let { sipLastUnmuteApplyAtMs[it] = unmuteNow }
        }
    }

    /**
     * #1221 reopen: RECORD_AUDIO was granted mid-call while [callId] is live —
     * re-initialize the engine's capture on the RUNNING call so the far side
     * hears us again in THIS call (Option A), not only on the next one. The
     * engine result is observable host-side at this seam: [Invoked] = the
     * reopen lever ran, [Refused] = nothing reopened (notice must keep the
     * honest persisted state, Option B wording). #1249mic: [Invoked] alone
     * NEVER clears the notice any more — the seam arms the host-side
     * sound-count watch, and the notice clears only after microphone sound was
     * counted (Invoked + stream-proven). Lever ran without counted sound
     * retries the reopen once, then keeps the honest Option-B card.
     *
     * Exactly-once per grant: a repeat call for the same call before the flag
     * is reset returns the cached result without invoking the engine again
     * (the Allow onResult and the onResume return can both fire for one grant).
     * [micReopenReset] clears the flag when the permission is observed lost
     * again, so a revoke->grant cycle re-opens once more.
     *
     * Mute survives the reopen: after an invoked reopen the user's current mute
     * state is re-applied to the engine (a muted user stays muted; an unmuted
     * call keeps capture flowing).
     */
    fun reopenMicCaptureOnGrant(callId: String): MicReopenResult {
        micReopenedByCall[callId]?.let { cached -> return cached }
        val eng = engine
        val result =
            if (eng == null) MicReopenResult.Refused(MicReopenRefusal.NO_ENGINE)
            else runCatching { eng.reopenMicCapture(callId) }
                .getOrDefault(MicReopenResult.Refused(MicReopenRefusal.SDK_ERROR))
        micReopenedByCall[callId] = result
        if (result is MicReopenResult.Invoked) {
            val muted = _sipActiveCall.value?.isMuted ?: false
            // #1249 interop (one mute path): the reopened microphone's mute
            // re-apply funnels through applySipMute so #1294's stamp/latch/sync
            // discipline owns it — the old direct eng.setMute(muted) bypassed the
            // muted-since-ring latch arm, the single-site unmute stamp, the D2
            // slot-copy sync and the Telecom-ack reset. The re-apply is equal by
            // nature (the call's mute state did not change), so the equal no-op
            // would skip the engine re-drive the reopen needs: the reopen flag
            // re-drives the engine through this same single mute site.
            runCatching { applySipMute(muted, reapplyEngineEvenWhenEqual = true) }
            // #1249mic suggestion 2: Invoked alone never clears the notice — arm
            // the host-side sound-count watch (Invoked + stream-proven clears).
            armReopenSoundWatch(callId)
        } else {
            // #1249mic3 stale-refusal: a refused reopen record must not card a
            // call whose microphone sound still flows (late unhold rebuild or a
            // retry success). The same sound-count watch decides: counted sound
            // resolves PROVEN and clears the stale warning, while a genuine
            // no-capture refusal resolves DEAD (or stays unresolved) and keeps
            // the honest Option-B card. Real denials and failures preserved.
            armReopenSoundWatch(callId)
        }
        onSipLog("mic_reopen call=$callId result=${result.javaClass.simpleName}")
        return result
    }

    /** #1221 reopen: forget the per-call reopen flag (permission observed lost again). */
    fun micReopenReset(callId: String) {
        micReopenedByCall.remove(callId)
        cancelReopenSoundWatch(callId)
        micReopenRetried.remove(callId)
        micReopenResolved.remove(callId)
        resetReopenFlow(callId)
    }

    /**
     * #1249mic words blocker 1: true while microphone sound is really going out
     * (engine RTP sent advancing between the last two samples). The failure card
     * may only show when no sound really goes out.
     */
    fun micCaptureAdvancing(callId: String): Boolean {
        val now = engine?.getCallStats(callId) ?: return false
        val prev = micReopenLastStats[callId] ?: return false
        return now.packetsSent > prev.packetsSent && now.bytesSent > prev.bytesSent
    }

    /** #1249mic words: exact refusal reason behind the latest reopen result for [callId]. */
    fun micReopenRefusalForCall(callId: String): MicReopenRefusal? =
        (micReopenedByCall[callId] as? MicReopenResult.Refused)?.reason

    // #1249mic suggestion 2: host-side microphone-sound watch. The reopen lever
    // running without error (Invoked) never clears the notice by itself; the
    // notice clears only after this watch counts microphone sound flowing
    // upstream (engine stats RTP sent advancing, reset-aware) within the
    // window. While unresolved the notice stays; window expiry without sound
    // retries the reopen lever ONCE, then resolves DEAD (Option-B honest card).
    // DEAD is provisional: keep observing this call until counted sound proves
    // capture is flowing or the call ends.
    private fun armReopenSoundWatch(callId: String) {
        if (micReopenWatchJobs.containsKey(callId) || micReopenResolved.contains(callId)) return
        resolveReopenFlow(MicReopenFlow.UNRESOLVED, callId)
        engine?.getCallStats(callId)?.let { micReopenLastStats[callId] = it }
        val job = scope.launch { reopenSoundWatchLoop(callId) }
        micReopenWatchJobs[callId] = job
    }

    private fun cancelReopenSoundWatch(callId: String) {
        micReopenWatchJobs.remove(callId)?.cancel()
        micReopenLastStats.remove(callId)
    }

    private suspend fun reopenSoundWatchLoop(callId: String) {
        try {
            reopenSoundWatchLoopInner(callId)
        } finally {
            micReopenWatchJobs.remove(callId)
            micReopenLastStats.remove(callId)
        }
    }

    private suspend fun reopenSoundWatchLoopInner(callId: String) {
        var st = ReopenSampleState()
        var deadline = SystemClock.elapsedRealtime() + REOPEN_SOUND_WINDOW_MS
        var lastSampleAt = SystemClock.elapsedRealtime()
        var retried = false
        var dead = false
        while (true) {
            delay(MediaHealthMonitor.SAMPLE_INTERVAL_MS)
            val sampleAt = SystemClock.elapsedRealtime()
            val info = sipCallById(callId) ?: break
            val paused = info.isOnHold || info.holdPending || info.isMuted
            if (paused) {
                // Freeze the sound-count window while capture is intentionally
                // unavailable; elapsed hold/mute time must not expire it, and
                // the interruption resets the count to a fresh baseline so an
                // inherited delta across it can never promote PROVEN alone.
                deadline += sampleAt - lastSampleAt
                lastSampleAt = sampleAt
                st = ReopenSoundCount.observe(st, interrupted = true, null, null).state
                continue
            }
            lastSampleAt = sampleAt
            val snap = engine?.getCallStats(callId)
            if (snap != null) micReopenLastStats[callId] = snap
            val outcome =
                if (snap != null) {
                    ReopenSoundCount.observe(
                        st, false, snap.packetsSent.toLong(), snap.bytesSent.toLong(), REOPEN_SOUND_ADVANCE_TICKS
                    )
                } else {
                    // unusable stats are an interruption too: fresh baseline
                    ReopenSoundCount.observe(st, true, null, null)
                }
            st = outcome.state
            if (outcome.promoted) {
                resolveReopenFlow(MicReopenFlow.PROVEN, callId)
                return
            }
            if (dead || sampleAt < deadline) continue
            // window expired without counted sound
            if (!retried && !micReopenRetried.contains(callId)) {
                retried = true
                micReopenRetried.add(callId)
                onSipLog("mic_reopen sound not counted; retry reopen once call=$callId")
                micReopenedByCall.remove(callId)
                val retry = reopenMicCaptureOnGrant(callId)
                if (retry !is MicReopenResult.Invoked) {
                    resolveReopenFlow(MicReopenFlow.DEAD, callId)
                    dead = true
                    continue
                }
                st = ReopenSampleState()
                deadline = SystemClock.elapsedRealtime() + REOPEN_SOUND_WINDOW_MS
                continue
            }
            resolveReopenFlow(MicReopenFlow.DEAD, callId)
            dead = true
        }
        // call gone: the notice gates off with the call anyway; reset the flow
        // so a stale DEAD can never card a later granted call without a lever
        resetReopenFlow(callId)
    }

    private fun resolveReopenFlow(state: MicReopenFlow, callId: String) {
        // This is a single public flow, so only a currently live SIP call may
        // publish into it. A late watcher from an ended call cannot overwrite
        // the state belonging to the current call.
        if (sipCallById(callId)?.transportType != CallTransportType.SIP) return
        if (state != MicReopenFlow.UNRESOLVED) micReopenResolved.add(callId)
        micReopenFlowCallId = callId
        if (_micReopenFlow.value != state) _micReopenFlow.value = state
    }

    private fun resetReopenFlow(callId: String) {
        if (micReopenFlowCallId != callId) return
        micReopenFlowCallId = null
        if (_micReopenFlow.value != MicReopenFlow.PROVEN) _micReopenFlow.value = MicReopenFlow.PROVEN
    }

    /**
     * Telecom-originated mute update for [callId] (headset/car/system
     * mute, #599). Idempotent: ignores echoes of state we already
     * applied. Primary-leg only — a mute arriving on the secondary
     * leg's connection must not flip the primary (review R2).
     * #1178 acked semantics: a Telecom false that would forward-unmute a
     * muted call is applied only while Telecom has acked our mute=true for
     * that connection; unacked it is suppressed (privacy fail-safe) and our
     * mute is re-pushed to re-establish the ack. Genuine Telecom mute=true
     * always applies.
     * #1178 artefact gate: Telecom re-delivers its mute state to the
     * connection callbacks on call-state changes (hold/resume, second-call
     * creation, route change) without any service-wide true->false
     * transition; such a re-delivered false is an artefact and must not
     * forward-unmute an in-app-muted call even while the connection's ack
     * still reads true (the ack can be armed by our own push echo or a
     * headset mute echo long before the state change). A Telecom false
     * therefore reaches the seam only while the [telecomUnmuteOrigin] stamp
     * says Telecom itself transitioned muted true -> false off the bound
     * InCallService for this very leg (genuine Telecom-origin unmute:
     * headset/system unmute on the primary SIP leg); a stamp naming another
     * leg (cellular toggle/SIM unmute) or expired never blesses this leg.
     * #599: on SIP-only calls that service never binds, so the stamp can
     * never be set there; the window verdict
     * ([SipCallTransitions.shouldApplyTelecomUnmute]) additionally accepts
     * a false once the artefact window has passed when acked or
     * Telecom-originated, and keeps dropping app-muted unacked falses at
     * any age (fail-safe).
     */
    fun onSipTelecomMuteUpdated(callId: String, muted: Boolean) {
        val info = _sipActiveCall.value ?: return
        if (info.callId != callId) return
        // #1178-cell answer-cooldown settles with the answer's own
        // re-deliveries: close the window on the first primary-leg delivery
        // after its flip echo has passed, so a genuine unmute after the answer
        // window marks origin normally again. Pre-flip re-deliveries keep it
        // open until the flip echo arrives.
        if (AnswerFlipCooldown.settleReady()) AnswerFlipCooldown.settle()
        // #1178 consume the genuine-unmute origin stamp on every primary-leg
        // delivery (equal echoes included) so it can never bless a later
        // artefact re-delivery. #1178-cand2 per-leg scoping: the flip blesses
        // only when its stamp names this leg (post-primary-guard the delivering
        // callId IS the primary leg) and is still inside the window; a
        // mismatched or expired stamp is no marker (artefact path: suppress +
        // bounded re-push below), and the consume still clears it — one-shot.
        val origin = telecomUnmuteOrigin
        telecomUnmuteOrigin = null
        val genuineUnmute = origin != null &&
            origin.callId == callId &&
            SystemClock.elapsedRealtime() - origin.atMs < AnswerFlipCooldown.WINDOW_MS
        if (info.isMuted == muted) return
        val connection = sipConnections[callId]
        val acked = connection?.telecomAckedMuted == true
        val seamOk = SipCallTransitions.shouldApplyTelecomMute(info, muted, acked)
        // #599: on SIP-only calls the bound service never connects, so
        // genuineUnmute can never be set there and every headset unmute
        // was dropped. The window verdict replaces marker-only trust for
        // the false direction: genuine+acked as before, else the
        // artefact window must have passed AND (acked OR Telecom-origin
        // mute). Mute=true keeps the seam rule unchanged (always applies).
        val apply = if (muted) {
            seamOk
        } else {
            SipCallTransitions.shouldApplyTelecomUnmute(
                telecomAckedMuted = acked,
                genuineServiceTransition = genuineUnmute,
                muteOriginTelecom = sipMuteOriginTelecom,
                msSinceArtefactEvent = lastTelecomMuteArtefactAtMs?.let {
                    SystemClock.elapsedRealtime() - it
                }
            )
        }
        if (!apply) {
            // #1178 suppressed: Telecom false while this call is muted and
            // either our mute=true is unacked or Telecom never transitioned
            // muted true->false service-wide (echo/state-change artefact).
            // Never forward-unmute on it (privacy fail-safe). Re-push our mute
            // to re-establish the ack — bounded: once per forward event, and
            // events are state-change driven, so re-deliveries retry but
            // nothing loops on its own echo (the equal guard above already
            // returned for equal echoes).
            // #1230 D1: while a SIM call is answered/active the re-push is
            // service-wide through the bound InCallService and would mute the
            // SIM leg, so the same pure seam decides: local re-assert plus a
            // deferred Telecom re-push until the SIM call ends, never a push
            // while the gate is closed.
            val action = SipCallTransitions.decideMuteReassert(
                legIsPrimary = true,
                armed = true,
                userUnmutedLongBefore = false,
                simCallActive = cellularCallManager.simCallAnsweredOrActive()
            )
            when (action) {
                SipCallTransitions.MuteReassertAction.TELECOM_PUSH -> connection?.setMuted(true)
                SipCallTransitions.MuteReassertAction.LOCAL_APPLY -> {
                    applySipMute(true)
                    deferTelecomRepush()
                }
                SipCallTransitions.MuteReassertAction.NONE -> {}
            }
            return
        }
        // #599: record the origin of the state being applied (Telecom
        // mute -> Telecom origin; any applied unmute clears it).
        sipMuteOriginTelecom = muted
        applySipMute(muted)
    }

    fun setSipHold(callId: String, hold: Boolean, source: VoipConnection? = null): Boolean {
        // #1178 hold/resume is exactly the call-state change whose Telecom
        // mute re-delivery must stay an artefact: drop any stale genuine-unmute
        // transition before Telecom reports the new call state.
        telecomUnmuteOrigin = null
        markTelecomMuteArtefactEvent()
        val operation = if (hold) "hold" else "resume"
        val liveEngine = engine
        if (liveEngine == null) {
            onSipLog("SIP $operation failed: engine unavailable")
            return false
        }
        val connection = sipConnections[callId]
        if (source != null && source !== connection) {
            onSipLog("SIP $operation failed: stale connection")
            return false
        }
        val current = sipCallById(callId)
        if (current == null) {
            onSipLog("SIP $operation failed: not accepted")
            return false
        }
        // #827/#1355: Telecom may ask this connection to hold while a SIM call
        // rings. The engine must NOT be held while the SIM only rings (SIP stays
        // live both ways, #827) but Telecom must see STATE_HELD or it disconnects
        // SIP on a 5s timeout and then answers the SIM. So we park: report HELD
        // to Telecom now, keep the engine running, and apply the real engine hold
        // only once the SIM is actually answered (snapshot ringing->ACTIVE). If
        // the SIM ends unanswered / is replaced, or Telecom asks to unhold while
        // parked, we clear the park and report ACTIVE again.
        val telecomHoldWhileSimRinging = isTelecomHoldWhileSimRinging(
            telecomRequested = source != null,
            hold = hold,
            cellularPhase = cellularCallManager.snapshot.value.primary?.phase
        )
        if (telecomHoldWhileSimRinging) {
            val parked = parkedTelecomHold
            if (parked != null && parked.sipCallId == callId) {
                onSipLog("SIP hold parked: Telecom hold while SIM ringing (already parked)")
                connection?.setOnHold()
                scheduleParkedTelecomHoldTimeout(callId, parked.token)
                return true
            }
            val token = ++parkedTelecomHoldToken
            val ringingSim = cellularCallManager.snapshot.value.primary
            parkedTelecomHoldStartedAtMs = SystemClock.elapsedRealtime()
            parkedTelecomHold = ParkedTelecomHold(
                sipCallId = callId,
                ringingSimCallId = ringingSim?.callId
                    ?.takeIf { ringingSim.phase == CallPhase.INCOMING || ringingSim.phase == CallPhase.RINGING },
                token = token
            )
            // Satisfy Telecom's hold wait without touching the engine (#827 audio).
            connection?.setOnHold()
            onSipLog("SIP hold parked: Telecom hold while SIM ringing")
            scheduleParkedTelecomHoldTimeout(callId, token)
            return true
        }
        // A real (non-ringing) Telecom hold supersedes any stale park for this leg.
        if (hold && source != null) clearParkedTelecomHold(callId)
        // #1355: Telecom unholding a leg we only parked (engine never held) must
        // NOT issue an engine resume; just clear the park and report ACTIVE.
        if (!hold && source != null) {
            val parked = parkedTelecomHold
            if (parked != null && parked.sipCallId == callId) {
                clearParkedTelecomHold(callId)
                connection?.setActive()
                onSipLog("SIP resume: cleared parked Telecom hold (engine was never held)")
                return true
            }
        }
        // #844: a hold that Telecom did not ask for is the user's own.
        if (hold && source == null) sipParkedByApp = null

        val pending = pendingHolds.pendingFor(callId)
        // #1580: Telecom's own hold request (source) can arrive after the app already
        // held this leg for the SIM answer. Refusing it made the caller report
        // ACTIVE, and Telecom then held the SIM call. App and user holds
        // (source == null) keep the normal path and its refusal.
        if (hold && source != null && pending == null &&
            SipCallTransitions.telecomHoldAlreadySatisfied(current.localHold)
        ) {
            // Android Connection: "Connection.setOnHold should be within the onHold() body".
            connection?.setOnHold()
            return true
        }
        if (pending != null) {
            // Double-toggle join: move the target only; at most one op stays in flight.
            val followUp = pendingHolds.join(callId, hold)
            if (followUp == null) return true
            return runHoldIssue(liveEngine, connection, followUp)
        }

        val pendingInfo = SipCallTransitions.hold(current, callId, hold)
        if (pendingInfo == null) {
            onSipLog("SIP $operation failed: not accepted")
            return false
        }
        val baseline = HoldBaseline(
            localHold = current.localHold == LocalHoldState.HELD,
            remoteHold = current.remoteHold,
            phase = current.phase
        )
        val issue = pendingHolds.begin(callId, hold, baseline)
        // Pending is a separate field: isOnHold/phase stay at the confirmed baseline.
        publishSipCall(callId, pendingInfo)
        scheduleHoldTimeout(callId, issue.token)
        return runHoldIssue(liveEngine, connection, issue)
    }

    private fun runHoldIssue(eng: SipEngine, connection: VoipConnection?, issue: HoldIssue): Boolean {
        var outcome = issueHoldAttempt(eng, issue)
        while (outcome is HoldOutcome.FollowUp) {
            outcome = issueHoldAttempt(eng, outcome.issue)
        }
        if (eng !== engine || connection !== sipConnections[issue.callId]) {
            val pending = pendingHolds.pendingFor(issue.callId)
            pendingHolds.drop(issue.callId)
            // A replaced call that still exists must not stay stuck in PENDING; an
            // ended call has nothing left to restore.
            if (pending != null && sipCallById(issue.callId) != null) {
                resolveHoldExpiry(
                    HoldExpiry(issue.callId, issue.token, pending.baseline, pending.lastIssued)
                )
            }
            return false
        }
        return when (outcome) {
            HoldOutcome.Accepted -> true
            // #57: engine confirmed reentrantly inside setHold; publish the
            // confirmed state now instead of waiting for a second signal.
            is HoldOutcome.ConfirmedWhileInFlight -> {
                publishConfirmedLocalHold(issue.callId, outcome.hold, late = false)
                // #462 caveat#1: a reentrant confirmation settles HERE, not via
                // onSipLocalHoldChanged, so cross-transport continuations must
                // complete from this path too (registration precedes the issue).
                executeCrossTransportActions(
                    crossTransportHolds.onSipHoldConfirmed(issue.callId, outcome.hold)
                )
                true
            }
            is HoldOutcome.Expired -> {
                resolveHoldExpiry(outcome.expiry)
                onSipLog("SIP ${if (issue.hold) "hold" else "resume"} failed: not accepted")
                false
            }
            // Unreachable: the while loop above drains every FollowUp.
            is HoldOutcome.FollowUp -> error("FollowUp reached settled when: ${outcome.issue}")
            HoldOutcome.Dropped -> false
        }
    }

    private fun issueHoldAttempt(eng: SipEngine, issue: HoldIssue): HoldOutcome {
        val accepted = acceptedSipHold(issue.callId, { sipCallById(issue.callId) }) {
            runCatching { eng.setHold(issue.callId, issue.hold) }.getOrDefault(false)
        }
        return pendingHolds.onEngineResult(issue, accepted)
    }

    private fun scheduleHoldTimeout(callId: String, token: Long) {
        scope.launch {
            // #57: timeout is per attempt; a follow-up resets the attempt
            // clock, so re-arm while the same token is still pending.
            while (true) {
                delay(PendingHoldRequests.CONFIRM_TIMEOUT_MS)
                val expiry = pendingHolds.expireIfTimedOut(
                    callId,
                    token,
                    SystemClock.elapsedRealtime()
                )
                if (expiry != null) {
                    resolveHoldExpiry(expiry)
                    return@launch
                }
                if (pendingHolds.pendingFor(callId)?.token != token) return@launch
            }
        }
    }

    /**
     * Executes [CrossTransportHoldTracker] actions. Rollbacks are scoped to
     * legs that did not exist at registration (baselines are never touched),
     * and a cancelled SIP dial resumes a held cellular leg only when no SIP
     * leg end will do it via `clearSipActiveCall`'s auto-resume (no double toggle).
     */
    private fun executeCrossTransportActions(actions: List<CrossTransportHoldTracker.Action>) {
        for (action in actions) {
            when (action.kind) {
                CrossTransportHoldTracker.ActionKind.TOGGLE_CELLULAR -> {
                    // Revalidate the target: the tracked cellular leg may have
                    // ended or been replaced between confirmation and this
                    // action. Never toggle a different call.
                    val current = cellularCallManager.snapshot.value.primary
                    if (action.cellularCallId != null && current?.callId == action.cellularCallId) {
                        onSipLog("cross_transport_toggle_cellular sip=${action.sipCallId} confirmed=true")
                        cellularCallManager.toggleHold()
                    } else {
                        onSipLog(
                            "cross_transport_toggle_cellular_skipped " +
                                "sip=${action.sipCallId} tracked=${action.cellularCallId} " +
                                "current=${current?.callId}"
                        )
                    }
                }
                CrossTransportHoldTracker.ActionKind.RESUME_SIP -> {
                    // The SIM call may have been answered or placed while the hold was waiting.
                    // #1551: every tracked SIM call gates the resume, not only the snapshot
                    // primary - an engaged call can sit in secondary (ringing-first primary
                    // priority) or stay filtered out as quiet/hidden, so the snapshot alone
                    // cannot see it. Conference children ride their parent's state; ON_HOLD
                    // never gates so the swap confirmation itself is never blocked.
                    val cellPrimary = cellularCallManager.snapshot.value.primary?.phase
                    val cellSecondary = cellularCallManager.snapshot.value.secondary?.phase
                    val simEngaged = cellularCallManager.simCallEngaged() ||
                        UnifiedCallActionPlanner.CrossTransportSwapPolicy.simCallBlocksSipResume(cellPrimary) ||
                        UnifiedCallActionPlanner.CrossTransportSwapPolicy.simCallBlocksSipResume(cellSecondary)
                    if (simEngaged) {
                        onSipLog("cross_transport_resume_skipped sip=${action.sipCallId} cellular=$cellPrimary sim_engaged=true")
                    } else {
                        action.sipCallId?.let { setSipHold(it, false) }
                    }
                }
                CrossTransportHoldTracker.ActionKind.ROLLBACK_CELLULAR_DIAL -> {
                    // Revalidate the target: the contingent cellular leg may
                    // have ended or been replaced between the dial and this
                    // rollback. Hang up only the tracked leg, never a
                    // replacement, and never the baseline leg.
                    val current = cellularCallManager.snapshot.value.primary
                    if (current != null && current.callId == action.cellularCallId &&
                        current.callId != action.baselineCellularCallId
                    ) {
                        onSipLog("cross_transport_rollback_cellular_dial cell=${current.callId} sip_hold_unconfirmed")
                        cellularCallManager.hangup(current.callId)
                        _lastCallError.value = StrictErrorState(message = appContext.getString(R.string.route_err_sip_busy))
                    } else {
                        onSipLog(
                            "cross_transport_rollback_cellular_dial_skipped " +
                                "tracked=${action.cellularCallId} baseline=${action.baselineCellularCallId} " +
                                "current=${current?.callId}"
                        )
                    }
                }
                CrossTransportHoldTracker.ActionKind.CANCEL_SIP_OUTGOING -> {
                    pendingSipOutgoing.clear()
                    val active = _sipActiveCall.value
                    val secondary = _sipSecondaryLeg.value
                    var hungUpPrimary = false
                    if (active != null && active.callId != action.baselineSipCallId && mayAppEndCall(active)) {
                        onSipLog("cross_transport_cancel_sip_outgoing sip=${active.callId} cellular_hold_unconfirmed")
                        hangupSipCall(active.callId)
                        hungUpPrimary = true
                    }
                    if (secondary != null && secondary.callId != action.baselineSipCallId && mayAppEndCall(secondary)) {
                        onSipLog("cross_transport_cancel_sip_outgoing sip=${secondary.callId} cellular_hold_unconfirmed")
                        hangupSipCall(secondary.callId)
                    }
                    // clearSipActiveCall auto-resumes cellular ONLY when the
                    // primary SIP leg ends with no surviving secondary; a
                    // secondary-only cancel (or a promoted survivor) never
                    // triggers it, so restore cellular here in those cases.
                    val autoResumeOnPrimaryEnd = hungUpPrimary && secondary == null
                    if (!autoResumeOnPrimaryEnd) {
                        val cell = cellularCallManager.snapshot.value.primary
                        if (cell?.phase == CallPhase.ON_HOLD) cellularCallManager.toggleHold()
                    }
                    _lastCallError.value = StrictErrorState(message = appContext.getString(R.string.route_err_sip_busy))
                }
            }
        }
    }

    /**
     * Mirrors [scheduleHoldTimeout] for cross-transport contingencies: after
     * each confirm window, re-observe the cellular snapshot (a raced ON_HOLD
     * still confirms), then expire the token. Registration removal (confirm,
     * expiry hook, cancel, call end) stops the loop.
     */
    private fun scheduleCrossTransportTimeout(token: Long) {
        scope.launch {
            while (true) {
                delay(CrossTransportHoldTracker.CONFIRM_TIMEOUT_MS)
                val snap = cellularCallManager.snapshot.value
                executeCrossTransportActions(
                    crossTransportHolds.onCellularSnapshot(snap.primary?.callId, snap.primary?.phase)
                )
                if (!crossTransportHolds.isPending(token)) return@launch
                executeCrossTransportActions(
                    crossTransportHolds.expireIfTimedOut(token, SystemClock.elapsedRealtime())
                )
                if (!crossTransportHolds.isPending(token)) return@launch
            }
        }
    }

    /**
     * The contingent SIP dial never started: cancel its cellular-hold
     * contingency and resume the cellular leg if the toggle already took effect.
     */
    private fun cancelOutgoingSipHoldContingency(token: Long?) {
        if (token != null) crossTransportHolds.cancel(token)
        val cell = cellularCallManager.snapshot.value.primary
        if (cell?.phase == CallPhase.ON_HOLD) cellularCallManager.toggleHold()
    }

    /**
     * Resolves an expired pending hold request. A null [HoldExpiry.lastIssued]
     * means the engine refused every operation and never moved, so the
     * pre-request baseline is still the truth. Otherwise an operation was
     * accepted but never confirmed: the call becomes UNCERTAIN and Telecom
     * follows the last accepted direction, never the baseline.
     */
    private fun resolveHoldExpiry(expiry: HoldExpiry) {
        // #449/#462: an unconfirmed SIP hold cancels the cross-transport swap
        // scoped to THIS leg (cellular stays exactly as it was) and rolls back
        // a contingent outgoing cellular dial (see CrossTransportHoldTracker).
        executeCrossTransportActions(crossTransportHolds.onSipHoldExpired(expiry.callId))
        val lastIssued = expiry.lastIssued
        if (lastIssued == null) {
            updateSipCallById(expiry.callId) { current ->
                SipCallTransitions.restoreHoldBaseline(current, expiry.baseline)
            }
            // Re-sync Telecom with the restored local state (VoipConnection onHold/onUnhold direction).
            val connection = sipConnections[expiry.callId]
            if (expiry.baseline.localHold) connection?.setOnHold() else connection?.setActive()
            onSipLog("SIP hold/resume unconfirmed: rolled back")
            return
        }
        updateSipCallById(expiry.callId) { current ->
            SipCallTransitions.holdUncertain(current, expiry.callId, lastIssued)
        }
        // Telecom follows the last accepted engine direction; the coordinator UI
        // stays UNCERTAIN until a late confirmation arrives.
        val connection = sipConnections[expiry.callId]
        if (lastIssued) connection?.setOnHold() else connection?.setActive()
        onSipLog("SIP hold/resume unconfirmed: uncertain")
    }

    override fun onSipLocalHoldChanged(callKey: String, onHold: Boolean) {
        when (val signal = pendingHolds.onLocalSignal(callKey, onHold)) {
            is HoldSignalResult.Confirmed -> {
                // Issue #60: recording is ACTIVE-only; a confirmed hold
                // stops it before the phase leaves ACTIVE (the remote-hold
                // callback uses the same shared stop path).
                if (signal.hold) stopRecordingForHold(callKey)
                publishConfirmedLocalHold(callKey, signal.hold, late = signal.late)
                // #834: hold/resume is a captions pause boundary and a
                // generation boundary (DESIGN-C 5.2/5.4).
                captionPipelines[callKey]?.let { pipeline ->
                    pipeline.setPaused(SlowPhoneCalls.paused(signal.hold, sipCallById(callKey)))
                    pipeline.setGeneration(captionGeneration.incrementAndGet())
                    // The notification marker follows the phase, not "a call exists".
                    if (signal.hold) _captionsActive.value = false
                }
                // #449/#462: cross-transport continuations wait for this
                // confirmation before touching the other transport. A late
                // confirmation after expiry finds no registration (no-op).
                executeCrossTransportActions(
                    crossTransportHolds.onSipHoldConfirmed(callKey, signal.hold)
                )
            }
            HoldSignalResult.Dropped -> Unit
        }
    }

    /** #1564: nobody asked for this hold, but it is real: show it, so the user can resume. */
    override fun onSipHoldNotEnded(callKey: String) {
        captionPipelines[callKey]?.setPaused(true)
        publishConfirmedLocalHold(callKey, hold = true, late = false)
        if (captionPipelines[callKey] != null) _captionsActive.value = false
        onSipLog("sip_mic_reopen hold not ended, shown as hold")
    }

    /**
     * Publishes a confirmed local hold/resume (#57). Telecom follows only
     * when the snapshot actually accepted the transition (ended-phase and
     * identity guards in [SipCallTransitions.confirmedLocalHold]).
     */
    private fun publishConfirmedLocalHold(callKey: String, hold: Boolean, late: Boolean) {
        val published = updateSipCallById(callKey) { current ->
            SipCallTransitions.confirmedLocalHold(current, callKey, hold)
        }
        if (!published) return
        val connection = sipConnections[callKey]
        if (hold) connection?.setOnHold() else connection?.setActive()
        if (late) onSipLog("SIP hold/resume confirmed after expiry")
    }

    private fun sipCallById(callId: String): UnifiedCallInfo? {
        val secondary = _sipSecondaryLeg.value
        if (secondary?.callId == callId) return secondary
        return _sipActiveCall.value?.takeIf { it.callId == callId }
    }

    // #1355: parked Telecom hold (engine NOT held) helpers.
    private fun clearParkedTelecomHold(callId: String? = null): ParkedTelecomHold? {
        val parked = parkedTelecomHold ?: return null
        if (callId != null && parked.sipCallId != callId) return null
        parkedTelecomHold = null
        return parked
    }

    private fun hasParkedTelecomHold(callId: String): Boolean =
        parkedTelecomHold?.sipCallId == callId

    private fun scheduleParkedTelecomHoldTimeout(callId: String, token: Long) {
        // One watchdog per park: re-scheduling replaces the timer instead of
        // stacking loops. The overall bound is pinned to the park's creation
        // time, so a repeat hold cannot extend it forever.
        parkedTelecomHoldWatchdogJob?.cancel()
        parkedTelecomHoldWatchdogJob = scope.launch {
            while (true) {
                delay(PARKED_TELECOM_HOLD_TIMEOUT_MS)
                val parked = parkedTelecomHold ?: return@launch
                if (parked.token != token || parked.sipCallId != callId) return@launch
                val cell = cellularCallManager.snapshot.value.primary
                val cellPhase = cell?.phase
                val parkedRinging = cell != null &&
                    cell.callId == parked.ringingSimCallId &&
                    (cellPhase == CallPhase.INCOMING || cellPhase == CallPhase.RINGING)
                if (parkedRinging) {
                    // The parked SIM is still legitimately ringing/incoming:
                    // re-arm instead of expiring, otherwise the watchdog would
                    // clear the park and resume Telecom while the SIM is still
                    // live, re-exposing the 5 s Telecom answer race. No engine
                    // call happens here (#827: the engine was never held).
                    if (SystemClock.elapsedRealtime() - parkedTelecomHoldStartedAtMs >=
                        PARKED_TELECOM_HOLD_MAX_MS
                    ) {
                        // Overall bound: give the park up and resume Telecom
                        // only. The SIP leg itself is left engine-live.
                        parkedTelecomHold = null
                        sipConnections[callId]?.setActive()
                        onSipLog("SIP hold park overall bound reached: resumed Telecom (engine was never held)")
                        return@launch
                    }
                    continue
                }
                // The parked SIM is answered or gone: resolve through the normal
                // park path (real engine hold after answer, Telecom-only resume
                // if it ended unanswered). Stop re-arming; that path owns the
                // park from here. If it did not resolve (e.g. another SIM call
                // replaced the parked one), the park is stale: release it
                // Telecom-only instead of letting it stick.
                val before = parkedTelecomHold
                applyParkedTelecomHoldIfAnswered(callId)
                if (parkedTelecomHold === before) {
                    parkedTelecomHold = null
                    sipConnections[callId]?.setActive()
                    onSipLog("SIP hold park stale: resumed Telecom (engine was never held)")
                }
                return@launch
            }
        }
    }

    /**
     * #1355: SIM actually answered while a Telecom hold was parked. Apply the
     * real engine hold now (SIM is no longer ringing so the ringing predicate is
     * false). Uses source=connection so the #844 sipParkedByApp=null side effect
     * is NOT triggered (this is Telecom-driven, not a user/app hold). Idempotent:
     * a missing/mismatched park is a no-op; the planner guard in
     * pauseActiveSipCallIfAny prevents a duplicate engine hold.
     */
    private fun applyParkedTelecomHoldIfAnswered(sipCallId: String) {
        val parked = parkedTelecomHold ?: return
        if (parked.sipCallId != sipCallId) return
        val cell = cellularCallManager.snapshot.value.primary
        val cellPhase = cell?.phase
        // Only apply once the SIM is no longer ringing. If called before the
        // answer takes effect (SIM still INCOMING/RINGING), leave the park for
        // the snapshot ringing->ACTIVE transition; applying now would re-enter
        // the ringing-refusal/park branch.
        if (cellPhase == CallPhase.INCOMING || cellPhase == CallPhase.RINGING) return
        val connection = sipConnections[sipCallId] ?: run {
            parkedTelecomHold = null
            return
        }
        // SIM ended/went idle before we applied: there is nothing to hold for;
        // just release the park and keep SIP active (engine was never held).
        if (cell == null || cellPhase == CallPhase.IDLE || cellPhase == CallPhase.ENDED ||
            cellPhase == CallPhase.DISCONNECTING
        ) {
            parkedTelecomHold = null
            connection.setActive()
            onSipLog("SIP hold park cleared: SIM no longer active (engine was never held)")
            return
        }
        parkedTelecomHold = null
        // SIM is no longer ringing -> isTelecomHoldWhileSimRinging is false, so
        // this performs a real engine hold. source=connection keeps the #844
        // "user parked it" marker untouched.
        val ok = setSipHold(sipCallId, true, source = connection)
        if (!ok) {
            // Engine hold could not be issued; keep Telecom consistent.
            connection.setActive()
            onSipLog("SIP hold park apply failed: resumed Telecom")
        } else {
            onSipLog("SIP hold park applied: engine hold issued after SIM answer")
        }
    }

    /**
     * #1355: SIM ringing ended without an answer (rejected/missed/cancelled/replaced)
     * while a Telecom hold was parked. Engine was never held, so only clear the
     * park and tell Telecom ACTIVE again.
     */
    private fun resumeParkedTelecomHoldIfUnanswered(ringingSimCallId: String?) {
        val parked = parkedTelecomHold ?: return
        if (ringingSimCallId != null && parked.ringingSimCallId != null &&
            parked.ringingSimCallId != ringingSimCallId
        ) {
            return
        }
        parkedTelecomHold = null
        val connection = sipConnections[parked.sipCallId]
        connection?.setActive()
        onSipLog("SIP hold park cleared: SIM ended unanswered (engine was never held)")
    }

    /**
     * #840: the coordinator slot for a live engine leg can be lost over a
     * transient empty compose (quiet-leg displacement window, engine-shutdown
     * reentrancy, connect-slot races). Rebuild a minimal snapshot from the
     * tracked Telecom connection so the connect/video sinks can republish
     * instead of dropping - dropping leaves the in-call UI blank (no
     * primaryCall, no End-call node) while the SIP leg stays engine-live and
     * orphaned until an outside hangup.
     */
    private fun rebuildSipCallInfo(callKey: String): UnifiedCallInfo? {
        if (callKey.isBlank() || callKey in endedSipCallKeys) return null
        val conn = sipConnections[callKey] ?: return null
        // #49 fix: the repository read stays only to canonicalize the account
        // id for lineId. Label, video permission, audio-only-provider verdict
        // and encryption pins come from the INVITE-published per-call record,
        // never from the live account (which may have been renamed/edited
        // since INVITE). With no record, fail closed to the most restrictive
        // values (label = conn.accountId, video off, audio-only provider true).
        val account = (conn.accountId.takeIf { it.isNotBlank() })?.let { sipAccountRepository.getAccount(it) }
        val pins = SipCallTransitions.rebuiltSipPins(publishedSipCallPins, callKey, conn.accountId)
        val info = UnifiedCallInfo(
            callId = callKey,
            transportType = CallTransportType.SIP,
            lineId = account?.let { CallLineId.Sip(account.id) } ?: CallLineId.Sip(conn.accountId),
            lineLabel = pins.lineLabel,
            remoteNumber = conn.remoteNumber,
            remoteName = conn.remoteName,
            isIncoming = conn.isIncoming,
            phase = if (conn.isIncoming) CallPhase.INCOMING else CallPhase.DIALING,
            audioRoute = engine?.currentRoute(callKey) ?: AudioRoute.EARPIECE,
            availableRoutes = engine?.availableRoutes() ?: setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER),
            availableCaptureRoutes = engine?.availableCaptureRoutes()
                ?: setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER),
            engineCanHold = engine?.canHold() ?: true,
            mediaEncryption = pins.mediaEncryption,
            signalingEncrypted = pins.signalingEncrypted,
            // #750 Part B / #49 fix: the rebuilt snapshot keeps the INVITE
            // pins instead of greying/hiding/refusing video on a video-enabled
            // account or allowing it on an audio-only-provider line.
            pinnedAudioOnlyProvider = pins.pinnedAudioOnlyProvider,
            videoEnabled = pins.videoEnabled
        )
        publishSipCall(callKey, info)
        return sipCallById(callKey)
    }

    private fun publishSipCall(callId: String, info: UnifiedCallInfo) {
        // #49 fix: capture the first-published (INVITE) pins; later publishes
        // (hold pending, rebuild) must never overwrite them.
        publishedSipCallPins.putIfAbsent(callId, info)
        if (_sipSecondaryLeg.value?.callId == callId) {
            _sipSecondaryLeg.value = info
        } else {
            _sipActiveCall.value = info
        }
    }

    /**
     * #844 audit: the ring key for one SIP leg. A failed cast or blank id must
     * never fall back to the shared `sip:` prefix key (blank accountId would
     * produce `RingAccountKeys.sip("") == "sip:"`), which would bleed stored
     * settings across SIP accounts. The fallback is a per-call marker; the
     * ring decision must treat it as DEFAULT policy without a repository
     * lookup (never another account's stored settings).
     */
    private fun sipRingAccountKey(call: UnifiedCallInfo): String {
        val accountId = (call.lineId as? CallLineId.Sip)?.accountId
        if (!accountId.isNullOrBlank()) return RingAccountKeys.sip(accountId)
        return RingAccountKeys.SIP_UNKNOWN_REFUSED
    }



    /** #844: the SIP legs as the ring decision needs them. */
    private fun sipRingCalls(): List<RingCall> =
        listOfNotNull(_sipActiveCall.value, _sipSecondaryLeg.value).map { call ->
            RingCall(
                owner = SIP_RING_OWNER_PREFIX + call.callId,
                transport = RingTransport.SIP,
                accountKey = sipRingAccountKey(call),
                lineLabel = call.lineLabel,
                ringing = call.isIncoming && call.phase == CallPhase.INCOMING,
                occupancy = RingPolicy.occupancy(
                    call.phase,
                    heldHere = call.localHold == LocalHoldState.HELD,
                    parkedByApp = call.callId == sipParkedByApp,
                ),
                callerUri = call.remoteNumber.takeIf { it.isNotBlank() }
                    ?.let { android.net.Uri.fromParts("tel", it, null).toString() },
                screenedSilent = call.ringsQuietly,
                screeningTone = call.usesScreeningTone,
            )
        }

    // #1355 rollback helpers ------------------------------------------------

    /**
     * #1355: arm the rollback for a Telecom-requested hold honored in
     * [setSipHold] while a SIM call only rings. [sipCallId] is the held SIP
     * call; the arm dies on an answered SIM call, on any app-side answer park
     * ([pauseActiveSipCallIfAny]) or when the grace window passes with the SIM
     * call still ringing, which resumes the SIP call so #827's aim holds.
     */



    /**
     * #827: park the active SIP call because a SIM call was answered. Called
     * from the app's answer dispatch, from the snapshot answer transition
     * (answers made outside the app: headset, watch, system UI) and from the
     * quiet-call answer path in CellularCallManager. Never called for a SIM
     * call that is only ringing: SIP then stays live both ways and the caller
     * hears only the call-waiting tone from [IncomingRingController].
     */
    private fun pauseActiveSipCallIfAny() {
        val sip = _sipActiveCall.value ?: return
        if (!UnifiedCallActionPlanner.shouldPauseSipOnCellularAnswer(sip.phase, sip.isOnHold)) {
            // #1355: even when the planner would not park (e.g. already on hold),
            // a parked Telecom hold must still be resolved once the SIM is answered.
            if (hasParkedTelecomHold(sip.callId)) {
                applyParkedTelecomHoldIfAnswered(sip.callId)
            }
            return
        }
        // #1355: Telecom hold was parked (STATE_HELD reported, engine NOT held)
        // while the SIM was only ringing. The SIM is now answered, so apply the
        // real engine hold. source=connection keeps #844 sipParkedByApp untouched;
        // the planner guard above makes this idempotent (no double engine hold).
        if (hasParkedTelecomHold(sip.callId)) {
            applyParkedTelecomHoldIfAnswered(sip.callId)
            return
        }
        // A second SIM call can come in before our own hold for the first is confirmed.
        val userIsParkingIt = sip.localHold == LocalHoldState.PENDING_HOLD && sipParkedByApp != sip.callId
        if (setSipHold(sip.callId, true) && !userIsParkingIt) sipParkedByApp = sip.callId
    }

    // #831: the second half of leaving Bluetooth; a newer request replaces it.
    private var bluetoothLeaveJob: Job? = null

    // #831: repeats a Bluetooth request that the closing old link undid.
    private val bluetoothQuickReturn = BluetoothQuickReturn()
    private var bluetoothRepeatJob: Job? = null

    // #1460: the late/lost headset notice and its one retry.
    private val _bluetoothHeadsetNotice =
        MutableStateFlow<BluetoothHeadsetNoticePolicy.Notice?>(null)
    val bluetoothHeadsetNotice = _bluetoothHeadsetNotice.asStateFlow()
    /** #1477 Shri GO: exact Android status line for the failed/lost More-info. */
    private val _bluetoothHeadsetStatus = MutableStateFlow<String?>(null)
    val bluetoothHeadsetStatus: StateFlow<String?> = _bluetoothHeadsetStatus.asStateFlow()
    private var bluetoothHeadsetNoticeJob: Job? = null
    private var bluetoothHeadsetNoticeCallId: String? = null
    private var bluetoothHeadsetNoticeState = BluetoothHeadsetNoticePolicy.State()
    /** The notice the user last saw on this call; null after a clear. */
    private var bluetoothHeadsetNoticeShown: BluetoothHeadsetNoticePolicy.Notice? = null
    /** Elapsed realtime when this call's notice window started (fresh per call). */
    private var bluetoothHeadsetNoticeSinceMs: Long? = null
    private var bluetoothHeadsetStatusReceiver: BroadcastReceiver? = null
    /**
     * #1477 repair: a Bluetooth attempt is waiting for its failed-link
     * microphone recovery; armed by the attempt, disarmed by the recovery.
     */
    private var bluetoothMicRecoveryArmed = false

    /** The policy state of [callId]; a different call starts fresh. */
    private fun headsetNoticeStateFor(callId: String): BluetoothHeadsetNoticePolicy.State {
        if (bluetoothHeadsetNoticeCallId != callId) {
            bluetoothHeadsetNoticeCallId = callId
            bluetoothHeadsetNoticeState = BluetoothHeadsetNoticePolicy.State()
            bluetoothHeadsetNoticeShown = null
            HeadsetStatusRecorder.reset()
            bluetoothHeadsetNoticeSinceMs = SystemClock.elapsedRealtime()
            _bluetoothHeadsetStatus.value = null
            bluetoothMicRecoveryArmed = false
        }
        return bluetoothHeadsetNoticeState
    }

    /** Runs while a SIP call lives, following whichever call is the active one. */
    private fun startBluetoothHeadsetNoticeTick() {
        if (bluetoothHeadsetNoticeJob?.isActive == true) return
        registerBluetoothHeadsetStatusReceiver()
        bluetoothHeadsetNoticeJob = scope.launch {
            try {
                var delayMs = BLUETOOTH_HEADSET_TICK_MS
                while (true) {
                    delay(delayMs)
                    val info = _sipActiveCall.value ?: break
                    val noticeState = headsetNoticeStateFor(info.callId)
                    val (result, next) = BluetoothHeadsetNoticePolicy.tick(
                        nowMs = SystemClock.elapsedRealtime(),
                        state = noticeState,
                        status = HeadsetStatusRecorder.snapshot(),
                        headsetUp = engine?.headsetAudioUp(),
                        route = info.requestedAudioRoute,
                        callActive = info.phase == CallPhase.ACTIVE && !info.isOnHold,
                        // Asked again at every check until it counts: the first
                        // answer after the app starts comes before the list is loaded.
                        headsetConnected = !noticeState.wanted &&
                            (noticeState.bluetoothSent || info.requestedAudioRoute == AudioRoute.BLUETOOTH) &&
                            engine?.connectedCallHeadsetNotWatch() == true
                    )
                    delayMs = result.recheckAfterMs ?: BLUETOOTH_HEADSET_TICK_MS
                    bluetoothHeadsetNoticeState = next
                    val notice = result.notice.takeIf { it != BluetoothHeadsetNoticePolicy.Notice.NONE }
                    // #1477 Shri DECIDED: failed/lost alerts once (tone + vibration,
                    // silent vibrates only); clear on recovery is silent. A notice that
                    // stays the same never alerts again; re-entry after a clear does.
                    if (notice in listOf(
                            BluetoothHeadsetNoticePolicy.Notice.NOT_CONNECTED,
                            BluetoothHeadsetNoticePolicy.Notice.LOST
                        ) && bluetoothHeadsetNoticeShown != notice
                    ) {
                        HeadsetNoticeAlert.playWarning(context)
                        // Shri: the failed/lost notice replaces the older Bluetooth
                        // route-error banner instead of showing beside it.
                        if (_lastCallError.value?.message?.contains("Bluetooth") == true) consumeCallError()
                    }
                    bluetoothHeadsetNoticeShown = notice
                    _bluetoothHeadsetNotice.value = notice
                    // #1477 repair: the headset refused the voice link (never
                    // connected, or refused again after the retry/Try), so the
                    // microphone stayed on the refused SCO link and the other
                    // side hears nothing. Give it back to the phone once per
                    // failed attempt; armed by every Bluetooth attempt below,
                    // the run disarms. An emergency call never holds: the
                    // recovery releases the link without the hold/resume the
                    // other side would see (TWOFAULTS fault 1).
                    if (result.restore && bluetoothMicRecoveryArmed) {
                        bluetoothMicRecoveryArmed = false
                        engine?.restorePhoneMicrophone(info.callId, allowHold = mayAppEndCall(info))
                    }
                    // #1477 Shri GO: More-info status line on failed/lost only, never
                    // while connecting; only fields Android delivered for this call.
                    _bluetoothHeadsetStatus.value = when (notice) {
                        BluetoothHeadsetNoticePolicy.Notice.NOT_CONNECTED,
                        BluetoothHeadsetNoticePolicy.Notice.LOST ->
                            bluetoothHeadsetNoticeSinceMs?.let { HeadsetStatusRecorder.statusLine(it) }
                                ?.takeIf { it.isNotEmpty() } ?: null
                        else -> null
                    }
                    // #1477 TWOFAULTS fault 1: the automatic retry must never run on an
                    // emergency call — it can silence the caller there, and the failed-link
                    // recovery is skipped (mayAppEndCall false, never held). "Try headset"
                    // stays manual; the emergency recovery releases the link without the hold.
                    if (result.retry && mayAppEndCall(info)) {
                        bluetoothMicRecoveryArmed = true
                        engine?.retryHeadsetAudio(info.callId)
                    }
                }
            } finally {
                _bluetoothHeadsetNotice.value = null
                bluetoothHeadsetNoticeShown = null
                unregisterBluetoothHeadsetStatusReceiver()
            }
        }
    }

    /** #1477 Shri GO: small extra receiver, reads and records the last status only. */
    private fun registerBluetoothHeadsetStatusReceiver() {
        if (bluetoothHeadsetStatusReceiver != null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val now = SystemClock.elapsedRealtime()
                when (intent.action) {
                    BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED ->
                        HeadsetStatusRecorder.recordAudio(
                            intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1).takeIf { it != -1 },
                            intent.getIntExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, -1).takeIf { it != -1 },
                            now
                        )
                    BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED ->
                        HeadsetStatusRecorder.recordConnection(
                            intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1).takeIf { it != -1 },
                            now
                        )
                    AudioManager.ACTION_SCO_AUDIO_STATE_CHANGED,
                    AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED ->
                        HeadsetStatusRecorder.recordSco(
                            intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -2).takeIf { it != -2 },
                            now
                        )
                }
            }
        }
        val filter = IntentFilter(BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED).apply {
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            addAction(AudioManager.ACTION_SCO_AUDIO_STATE_CHANGED)
            addAction(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
        }
        // #1477 Astra DISAGREE a707f170 answer: RECEIVER_NOT_EXPORTED excludes the
        // Bluetooth system app's privileged broadcasts, so the profile events never
        // reached HeadsetStatusRecorder; a working SCO event proved nothing about
        // them. Exported with the BLUETOOTH sender permission: trusted platform
        // senders only, separate delivery requirements accounted (same receiver,
        // same thread, all four actions recorded last-wins).
        ContextCompat.registerReceiver(
            context, receiver, filter,
            Manifest.permission.BLUETOOTH, null,
            ContextCompat.RECEIVER_EXPORTED
        )
        bluetoothHeadsetStatusReceiver = receiver
    }

    private fun unregisterBluetoothHeadsetStatusReceiver() {
        val r = bluetoothHeadsetStatusReceiver ?: return
        runCatching { context.unregisterReceiver(r) }
        bluetoothHeadsetStatusReceiver = null
    }

    /** #1477 THREEOPEN fault 3: whether "Try headset" may be offered at all. */
    fun bluetoothHeadsetTryAllowed(): Boolean {
        val info = _sipActiveCall.value ?: return false
        return mayAppEndCall(info)
    }

    /** #1460: "Try headset" on the notice. */
    fun tryBluetoothHeadset() {
        // #1477 SMALL: on an emergency call "Try headset" has the same silent end
        // and the no-hold recovery may leave the microphone silent, so it is not
        // offered there at all.
        val emergencyInfo = _sipActiveCall.value ?: return
        if (!mayAppEndCall(emergencyInfo)) return
        selectAudioRoute(AudioRoute.BLUETOOTH)
        bluetoothMicRecoveryArmed = true
        _sipActiveCall.value?.let { engine?.retryHeadsetAudio(it.callId) }
    }

    /**
     * #831: on the way off Bluetooth the player moves first, and the headset is
     * released (Telecom, communication device) shortly after. See
     * [BluetoothAudioRoutePolicy.PLAYER_MOVE_WAIT_MS].
     */
    private fun selectSipAudioRoute(route: AudioRoute) {
        val callId = _sipActiveCall.value?.callId ?: return
        bluetoothRepeatJob?.cancel()
        if (route == AudioRoute.BLUETOOTH) {
            // Noted before the apply: it can block this thread for up to a second.
            bluetoothQuickReturn.on(
                BluetoothQuickReturn.Event.Chosen(
                    callId, route, SystemClock.elapsedRealtime(),
                    linkKept = bluetoothLeaveJob?.isActive == true
                )
            )
            applySipAudioRoute(route) // ends a pending leave unless it is refused
            return
        }
        // A second tap while the player is still leaving must wait as well.
        val leaving = bluetoothLeaveJob?.isActive == true
        bluetoothLeaveJob?.cancel()
        bluetoothLeaveJob = null
        val playerMoved = engine?.movePlayerOffBluetooth(callId, route) == true
        // Noted after the move, which blocks as well: the old link closes only from here.
        bluetoothQuickReturn.on(
            BluetoothQuickReturn.Event.Chosen(callId, route, SystemClock.elapsedRealtime())
        )
        if (!playerMoved && !leaving) {
            applySipAudioRoute(route)
            return
        }
        bluetoothLeaveJob = scope.launch {
            delay(BluetoothAudioRoutePolicy.PLAYER_MOVE_WAIT_MS)
            if (_sipActiveCall.value?.callId == callId) applySipAudioRoute(route)
        }
    }

    private fun applySipAudioRoute(route: AudioRoute) {
        val info = _sipActiveCall.value ?: return
        // #56 slice 7 Bluetooth-denial guard: refuse BEFORE any dispatch or
        // request-state transition, so a denied Bluetooth request never reaches
        // Telecom or the engine, never records itself in call state (slice-2
        // pending cannot stick on "Waiting for route") and the displayed route
        // stays previous. API < 31 has no BLUETOOTH_CONNECT: no-op there,
        // matching MainPermissionDecisions startup gating. Non-BT routes
        // short-circuit before any permission read (zero behavior change).
        val sdkAtLeast31 = Build.VERSION.SDK_INT >= 31
        val granted = !sdkAtLeast31 || route != AudioRoute.BLUETOOTH || bluetoothConnectGranted()
        if (!bluetoothRoutePermitted(route, sdkAtLeast31, granted)) {
            refuseBluetoothRoute(BluetoothRouteRefusal.PERMISSION_DENIED)
            return
        }
        // #840: the Telecom apply runs inside engine listener dispatch (video
        // connect routes to SPEAKER); an unwrapped throw there kills the
        // surface instead of surfacing the failure. Wrap so a refused apply
        // degrades instead of crashing the listener dispatch.
        val telecomApplied = runCatching { sipConnections[info.callId]?.switchAudioRoute(route) ?: true }
            .onFailure { e -> Log.w(TAG, "telecom route apply refused category=${e.javaClass.simpleName}") }
            .getOrDefault(true)
        if (route == AudioRoute.BLUETOOTH && !telecomApplied) {
            // Defense in depth: the Telecom apply failed (e.g. a platform
            // SecurityException despite granted permission). Refuse before the
            // request-state transition so nothing pending sticks on it either.
            refuseBluetoothRoute(BluetoothRouteRefusal.TELECOM_NOT_APPLIED)
            return
        }
        if (route == AudioRoute.BLUETOOTH) bluetoothLeaveJob?.cancel()
        // #831 D2: every refusal above returned before any Telecom/engine
        // dispatch, so reaching here means the request left for Telecom (and
        // the engine below); stamp it as the newest request dispatch.
        audioRouteRequestedAtElapsedMs = SystemClock.elapsedRealtime()
        // #178 defect 2: record the request BEFORE the engine call, re-reading
        // fresh state, so a synchronous engine confirmation published during
        // setAudioRoute is not nulled afterwards by audioRouteRequested for
        // the same request.
        val fresh = _sipActiveCall.value
        if (fresh?.callId == info.callId) {
            SipCallTransitions.audioRouteRequested(fresh, route)?.let { _sipActiveCall.value = it }
        }
        // #1477 WANTEDLATCH: remember per call that Android or the app sent it
        // to Bluetooth, at the moment requestedAudioRoute says BLUETOOTH. The
        // tick leaves a watch out: the headset list can still be loading here.
        if (route == AudioRoute.BLUETOOTH) {
            bluetoothHeadsetNoticeState = BluetoothHeadsetNoticePolicy.markBluetoothRequested(
                headsetNoticeStateFor(info.callId)
            )
        }
        val eng = engine
        if (route == AudioRoute.BLUETOOTH) {
            // #56 slice 7 defense in depth on the engine apply: a platform
            // SecurityException can never crash the click handler; the same
            // refusal/failure path surfaces instead. The apply failed before
            // any engine confirmation for it, so the optimistic request record
            // above is undone from the pre-engine snapshot - the pending
            // indicator cannot stick on a request that never reached the
            // engine, and the displayed route falls back to the previous
            // confirmation.
            runCatching { eng?.setAudioRoute(info.callId, route) }.onFailure { e ->
                Log.w(TAG, "bluetooth engine route refused category=" + e.javaClass.simpleName)
                val now = _sipActiveCall.value
                if (now?.callId == info.callId && fresh?.callId == info.callId) {
                    _sipActiveCall.value = fresh
                }
                refuseBluetoothRoute(BluetoothRouteRefusal.ENGINE_FAILED, e.javaClass.simpleName)
            }
        } else {
            eng?.setAudioRoute(info.callId, route)
        }
        // #56 slice 5: re-sample Android's actual routes once the request has
        // left for Telecom/engine. The platform can switch devices without an
        // AudioDeviceCallback (no addOnCommunicationDeviceChangedListener on
        // this base), and the stale actual hard-overrides the just-requested
        // route for the rest of the call, so refresh it here instead of waiting
        // for the next device add/remove. Only resample when a request was
        // actually dispatched: no Telecom connection and no engine means
        // nothing was asked for, and sample() is an inactive-safe no-op that
        // can neither register nor resurrect routes after stop().
        // #1477 repair: a Bluetooth attempt arms its failed-link microphone
        // recovery. A non-Bluetooth dispatch never disarms it: Telecom echoes
        // the fallback route while the headset is still wanted, and the wanted
        // latch in the notice policy already keeps the recovery off otherwise.
        if (route == AudioRoute.BLUETOOTH) bluetoothMicRecoveryArmed = true
        if (sipConnections.containsKey(info.callId) || eng != null) actualRouteProvider.sample()
    }

    /** #56 slice 7: BLUETOOTH_CONNECT re-checked at tap time, never cached. */
    private fun bluetoothConnectGranted(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    /** #856: why a Bluetooth route switch was refused; drives the honest reason. */
    internal enum class BluetoothRouteRefusal {
        PERMISSION_DENIED,
        TELECOM_NOT_APPLIED,
        ENGINE_FAILED,
    }

    /**
     * #56 slice 7 + #856 refusal/failure surface: the non-modal in-call
     * notice (InCallActivity renders it from lastCallError) plus a
     * category-only SIP-log line; no exception text and no user data.
     * #856: each cause states only what was actually reported, under a
     * neutral (non-"blocked") title, with the raw value in the message and
     * the log: permission-denied is claimed only on the permission path;
     * the Telecom path reports its not-applied result; the engine path
     * reports the exception type. The call itself continues unchanged.
     */
    private fun refuseBluetoothRoute(refusal: BluetoothRouteRefusal, rawCategory: String? = null) {
        // #831: the user is told below; the request is not repeated for them.
        bluetoothQuickReturn.on(BluetoothQuickReturn.Event.Refused)
        val (message, logReason) = when (refusal) {
            BluetoothRouteRefusal.PERMISSION_DENIED -> appContext.getString(
                R.string.route_err_bluetooth_permission
            ) to "permission_denied"
            BluetoothRouteRefusal.TELECOM_NOT_APPLIED -> appContext.getString(
                R.string.route_err_bluetooth_not_connected, "telecomApplied=false"
            ) to "telecom_not_applied"
            BluetoothRouteRefusal.ENGINE_FAILED -> appContext.getString(
                R.string.route_err_bluetooth_not_connected, rawCategory ?: "engine_failed"
            ) to "engine_failed"
        }
        _lastCallError.value = StrictErrorState(
            message = message,
        )
        onSipLog(
            "audio_route_bluetooth_refused reason=$logReason" +
                (rawCategory?.let { " category=$it" } ?: "")
        )
        Log.w(TAG, "bluetooth audio route refused reason=$logReason")
    }

    /**
     * Sends a SIP DTMF digit. Returns true only when the digit was normalized to
     * the supported keypad alphabet and accepted by the active SIP engine for the
     * intended call. Returns false on rejection (invalid/unsupported digit, no
     * engine, unknown/inactive call, or engine/send failure). Never logs the digit.
     */
    fun sendSipDtmf(callId: String, digit: Char): Boolean {
        val eng = engine
        if (eng == null) {
            onSipLog("DTMF refused: no SIP engine")
            return false
        }
        // Restrict transmission to the intended ACTIVE SIP call (primary or
        // secondary leg), not merely a known snapshot (#58 residual).
        SipCallTransitions.dtmfTargetCall(_sipActiveCall.value, _sipSecondaryLeg.value, callId)
            ?: run {
                onSipLog("DTMF refused: unknown or inactive call")
                return false
            }
        // Normalize once via common policy before reaching the engine/native code.
        val normalized = DtmfPolicy.normalize(digit) ?: run {
            onSipLog("SIP: invalid DTMF digit")
            return false
        }
        return eng.sendDtmf(callId, normalized)
    }

    /**
     * #831: Telecom's report, after [onSipAudioRouteUpdated] applied it. If the old
     * headset link took the user's new Bluetooth request down with it, the request
     * is repeated once; see [BluetoothQuickReturn].
     */
    fun repeatBluetoothAfterQuickReturn(current: AudioRoute, headsetAvailable: Boolean) {
        val callId = _sipActiveCall.value?.callId ?: return
        val action = bluetoothQuickReturn.on(
            BluetoothQuickReturn.Event.Reported(
                callId, current, headsetAvailable,
                atMs = SystemClock.elapsedRealtime()
            )
        )
        when (action) {
            BluetoothQuickReturn.Action.START_DELAY -> startBluetoothRepeatDelay()
            BluetoothQuickReturn.Action.STOP_DELAY -> bluetoothRepeatJob?.cancel()
            BluetoothQuickReturn.Action.KEEP, BluetoothQuickReturn.Action.REPEAT -> Unit
        }
    }

    private fun startBluetoothRepeatDelay() {
        bluetoothRepeatJob?.cancel()
        bluetoothRepeatJob = scope.launch {
            delay(BluetoothQuickReturn.REPEAT_DELAY_MS)
            val call = _sipActiveCall.value
            // The route buttons work before the other side answers, so the repeat does too.
            val active = call?.isOnHold == false && when (call.phase) {
                CallPhase.DIALING, CallPhase.RINGING, CallPhase.CONNECTING, CallPhase.ACTIVE -> true
                else -> false
            }
            val action = bluetoothQuickReturn.on(BluetoothQuickReturn.Event.RepeatDue(call?.callId, active))
            if (action != BluetoothQuickReturn.Action.REPEAT) return@launch
            Log.i(TAG, "bluetooth requested again: the old headset link ended after the request")
            applySipAudioRoute(AudioRoute.BLUETOOTH)
        }
    }

    fun onSipAudioRouteUpdated(current: AudioRoute, available: Set<AudioRoute>) {
        val info = _sipActiveCall.value ?: return
        // #831: Telecom still reports the headset while the player leaves it first
        // (selectSipAudioRoute). That echo must not undo the user's choice.
        if (current == AudioRoute.BLUETOOTH && bluetoothLeaveJob?.isActive == true) return
        // #831 dedupe: a framework echo for the route that is already
        // CONFIRMED (and whose comm device agrees) must not re-dispatch
        // the engine — every dispatch re-applies devices and can restart
        // streams. Skipping BEFORE the request stamp below keeps the
        // confirmed sides intact (audioRouteRequested would clear them)
        // and does not renew the dispatch stamp. A dead Bluetooth comm
        // device never skips (decision reads it live), so the D1/D4
        // recovery dispatches keep firing. Tap path is unaffected.
        val liveNow = _sipActiveCall.value
        if (liveNow?.callId == info.callId && engine != null &&
            SipCallTransitions.shouldSkipFrameworkRouteDispatch(liveNow, current, bluetoothCommDeviceActiveNow())
        ) {
            Log.i(
                "EvenStevenSip",
                "audio_route_dedupe_skip wanted=${current.name} confirmed=${liveNow.confirmedAudioRoute?.name}"
            )
            return
        }
        // #1165: on a device with no earpiece playback the engine never
        // offers EARPIECE, but Telecom keeps reporting its default
        // EARPIECE route. Recording + dispatching that echo overwrote a
        // user's SPEAKER choice (requested=EARPIECE, confirmed null ->
        // tile stuck on "Phone" while sound stayed on the loudspeaker).
        // Skip record+dispatch for an unoffered EARPIECE while the
        // engine list is non-empty; still refresh the clamped offered
        // set below so the chooser stops offering Phone.
        val engRoutesEarly = engine?.availableRoutes().orEmpty()
        if (engRoutesEarly.isNotEmpty() && current == AudioRoute.EARPIECE &&
            AudioRoute.EARPIECE !in engRoutesEarly
        ) {
            Log.i(
                "EvenStevenSip",
                "audio_route_dispatch_skip wanted=EARPIECE engineRoutes=$engRoutesEarly"
            )
            val afterSkip = _sipActiveCall.value
            if (afterSkip?.callId == info.callId) {
                SipCallTransitions.audioRouteUpdated(
                    afterSkip, afterSkip.audioRoute,
                    (available + engRoutesEarly) - AudioRoute.EARPIECE,
                    availableCaptureRoutes = engine?.availableCaptureRoutes() ?: afterSkip.availableCaptureRoutes
                )?.let { _sipActiveCall.value = it }
            }
            return
        }
        // #178 residual F1 (second site, mirrors selectSipAudioRoute): record
        // the framework route as the current request BEFORE the engine call,
        // so a synchronous engine report for this route is accepted instead
        // of being dropped as stale against the previous request (e.g. BT
        // disconnect -> Telecom earpiece while requested still says BT).
        val fresh = _sipActiveCall.value
        if (fresh?.callId == info.callId) {
            SipCallTransitions.audioRouteRequested(fresh, current)?.let { _sipActiveCall.value = it }
        }
        // #1477 WANTEDLATCH: remember per call that Android or the app sent it
        // to Bluetooth, at the moment requestedAudioRoute says BLUETOOTH. The
        // tick leaves a watch out: the headset list can still be loading here.
        if (current == AudioRoute.BLUETOOTH) {
            bluetoothHeadsetNoticeState = BluetoothHeadsetNoticePolicy.markBluetoothRequested(
                headsetNoticeStateFor(info.callId)
            )
        }
        // #831 D2: the framework route update is dispatched to the engine below,
        // so stamp it as the newest request dispatch.
        audioRouteRequestedAtElapsedMs = SystemClock.elapsedRealtime()
        // #599: a route dispatch is an artefact-causing event for the
        // mute re-delivery that follows it; stamp before dispatching.
        // #1477 WikiSteve check 1: a later Telecom echo of the still-wanted
        // Bluetooth route re-applies the dead link without a tap, so it arms the
        // failed-link microphone recovery again; the recovery keeps the capture
        // on the phone until the link really comes up.
        if (current == AudioRoute.BLUETOOTH) bluetoothMicRecoveryArmed = true
        markTelecomMuteArtefactEvent()
        engine?.setAudioRoute(info.callId, current)
        val engRoutes = engine?.availableRoutes().orEmpty()
        val after = _sipActiveCall.value
        if (after?.callId == info.callId) {
            // #178 F12: capture set is engine truth — Telecom `available` is
            // playback-only info and must not be merged into capture availability.
            // #1165: clamp the union so a device-less EARPIECE (Telecom
            // mask/default) is never offered when the engine list —
            // non-empty here — has no earpiece playback device.
            val clampedAvailable = if (engRoutes.isNotEmpty() && AudioRoute.EARPIECE !in engRoutes) {
                (available + engRoutes) - AudioRoute.EARPIECE
            } else {
                available + engRoutes
            }
            SipCallTransitions.audioRouteUpdated(
                after, current, clampedAvailable,
                availableCaptureRoutes = engine?.availableCaptureRoutes() ?: after.availableCaptureRoutes
            )?.let {
                _sipActiveCall.value = it
            }
        }
    }

    /**
     * #831 dedupe input: live platform comm-device read at decision
     * time, mirroring the engine-side helper of the same shape
     * (API 31+: TYPE_BLUETOOTH_SCO/TYPE_BLE_HEADSET, else legacy
     * isBluetoothScoOn; unreadable reads false). Synchronous read —
     * the provider's sampled snapshot can lag a just-cleared device,
     * and a dead BT route must never be taken for "already active".
     */
    private fun bluetoothCommDeviceActiveNow(): Boolean = runCatching {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                am.communicationDevice?.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        } else {
            @Suppress("DEPRECATION") am.isBluetoothScoOn
        }
    }.getOrDefault(false)

    // ---------------------------------------------------------------- VoipEngineListener

    override fun onRegistrationChanged(status: AccountStatus) {
        val previousStatus = _accountStatuses.value[status.accountId]
        val previousState = previousStatus?.state
        val previousAnswered = previousStatus?.answered == true
        _accountStatuses.value = _accountStatuses.value + (status.accountId to status)
        SipForegroundService.updateStatusNotification(appContext)
        // #1227: only a transition INTO REGISTERED proves a fresh connection;
        // a refresh also reports REGISTERED and must not flush the debt early.
        // (The #755 branch's onRegistrationAnswered is the sharper signal once
        // it lands; the tracker's single-shot due-clear keeps that switch safe.)
        if (status.state == RegistrationState.REGISTERED && status.answered &&
            !(previousState == RegistrationState.REGISTERED && previousAnswered)
        ) {
            lastRegisteredTransitionMs[status.accountId] = SystemClock.elapsedRealtime()
            // #1227 F4: engine callbacks arrive off-Main; the retry runs on
            // the coordinator scope, never inline on this thread.
            scope.launch { retryPendingByes(status.accountId) }
        }
        // #1227 pt2: any server-answered REGISTER received after a refresh
        // request (refresh included) proves the signalling path alive; send
        // the owed BYE at once instead of waiting for an INTO transition.
        val proofPending = refreshProofPending[status.accountId] == true
        if (proofPending && status.state == RegistrationState.REGISTERED && status.answered) {
            val requestedAt = refreshProofRequestedAtMs[status.accountId] ?: 0L
            if (SystemClock.elapsedRealtime() >= requestedAt) {
                refreshProofPending.remove(status.accountId)
                refreshProofRequestedAtMs.remove(status.accountId)
                lastRegisteredTransitionMs[status.accountId] = SystemClock.elapsedRealtime()
                onSipLog("sip_bye_refresh_proof")
                scope.launch { retryPendingByes(status.accountId) }
            }
        }
    }

    /**
     * #1227: remember that a BYE is still owed for a call the media watchdog
     * ended locally (RFC 3261 section 15.1 BYE over a dead transport cannot
     * be delivered; section 17.1.1 retransmissions die with the socket). The
     * immediate hangup in [requestSipEnd] still runs; if the stack retained
     * the call, [retryPendingByes] re-issues it after re-registration. The
     * tracker window bounds the debt (see PendingByeTracker.WINDOW_MS).
     */
    private fun recordPendingBye(info: UnifiedCallInfo) {
        val accountId = (info.lineId as? CallLineId.Sip)?.accountId ?: return
        pendingByes.record(info.callId, accountId, SystemClock.elapsedRealtime())
        scope.launch {
            delay(PendingByeTracker.WINDOW_MS)
            retryExpiredByes(SystemClock.elapsedRealtime())
        }
    }

    /**
     * #1227 F3: one retry attempt for [callId]; the debt is discharged only
     * when the engine accepted the hangup (Boolean true) or the dialog is
     * already gone (!hasCall). A refused hangup re-queues via [deferRetry]
     * so the next registration transition retries; nothing is dropped
     * single-shot. Never BYE twice: success confirms once, idempotent.
     */
    private fun attemptPendingBye(callId: String): Boolean {
        val owner = engine
        if (owner == null) {
            // #1227 review (b): the debt left the pending map when it became
            // due; re-arm it so a transient engine absence cannot orphan the
            // removed stash and drop the BYE forever.
            pendingByes.deferRetry(callId, SystemClock.elapsedRealtime())
            onSipLog("sip_bye_retry_refused_engine_gone")
            return false
        }
        val probe = runCatching { owner.hasCall(callId) }
        if (probe.isFailure) {
            // engine threw while probing: unknown, re-arm instead of discharge.
            pendingByes.deferRetry(callId, SystemClock.elapsedRealtime())
            onSipLog("sip_bye_retry_refused_probe_error")
            return false
        }
        if (!probe.getOrDefault(false)) {
            pendingByes.confirmDone(callId)
            onSipLog("sip_bye_retry_no_call")
            return true
        }
        val accepted = runCatching { owner.hangup(callId) }.getOrDefault(false)
        if (accepted) {
            pendingByes.confirmDone(callId)
            onSipLog("sip_bye_retry_sent")
            return true
        }
        pendingByes.deferRetry(callId, SystemClock.elapsedRealtime())
        onSipLog("sip_bye_retry_refused")
        return false
    }

    private fun retryPendingByes(accountId: String) {
        val due = pendingByes.dueForRegistration(accountId, SystemClock.elapsedRealtime())
        for (callId in due) attemptPendingBye(callId)
    }

    /**
     * #1227 F3 expiry: past the window the debt retries the final hangup a
     * bounded number of times (extension grants) before giving up honestly.
     */
    private fun retryExpiredByes(nowMs: Long) {
        val expired = pendingByes.allPending().filter { pendingByes.pastDeadline(it, nowMs) }
        for (callId in expired) {
            if (attemptPendingBye(callId)) continue
            // Refused at expiry: grant bounded extensions, then give up.
            val failures = pendingByes.failureCount(callId)
            if (failures >= 3) {
                pendingByes.confirmDone(callId)
                onSipLog("sip_bye_retry_expired_giveup")
                continue
            }
            pendingByes.extendDeadline(
                callId, SystemClock.elapsedRealtime() + PendingByeTracker.EXPIRY_EXTENSION_MS
            )
            onSipLog("sip_bye_retry_expired_extend")
            scope.launch {
                delay(PendingByeTracker.EXPIRY_EXTENSION_MS)
                retryExpiredByes(SystemClock.elapsedRealtime())
            }
        }
    }

    // #754 F8a: interrupted-badge slot keyed by callId (SipCallTransitions.kt);
    // reset on watchdog stop, cleared on recovery and on hold-pause.
    private val mediaInterruptedBadge = MediaInterruptedBadgeSlot()

    /**
     * #754: badge an interrupted call. [rtpOnlyInterrupt] (RTCP alive, RTP
     * absent) gets the no-sound wording; a total media absence gets the
     * connection-lost words. See SipCallTransitions.interruptedBadgeLabel.
     */
    private fun showMediaInterruptedBadge(info: UnifiedCallInfo, rtpOnlyInterrupt: Boolean) {
        val label = mediaInterruptedBadge.show(
            id = info.callId,
            currentBadge = info.detailBadge,
            label = SipCallTransitions.interruptedBadgeLabel(
                rtpOnlyInterrupt = rtpOnlyInterrupt,
                noSoundLabel = appContext.getString(R.string.in_call_no_sound_from_other_side),
                connectionLostLabel = appContext.getString(R.string.in_call_connection_lost),
            ),
        )
        updateSipCallById(info.callId) { current ->
            SipCallTransitions.mediaInterrupted(current, info.callId, label)
        }
    }

    private fun clearMediaInterruptedBadge(info: UnifiedCallInfo) {
        if (!mediaInterruptedBadge.isShownFor(info.callId)) return
        updateSipCallById(info.callId) { current ->
            val restore = mediaInterruptedBadge.clear(info.callId, current.detailBadge)
            if (restore == null) current else current.copy(detailBadge = restore)
        }
    }

    override fun onIncomingCall(
        callKey: String,
        accountId: String,
        number: String,
        name: String,
        hasVideoOffer: Boolean,
        hasDisplayName: Boolean,
        accountSnapshot: IncomingAccountSnapshot?,
        addressHidden: Boolean,
    ) {
        if (callKey.isBlank()) {
            onSipLog("Incoming SIP declined: blank call key")
            engine?.decline(callKey)
            return
        }
        // #55 tombstone: a duplicate/delayed callback for an ended key must
        // not resurrect the call.
        if (callKey in endedSipCallKeys) {
            onSipLog("Incoming SIP declined: ended-key tombstone hit")
            engine?.decline(callKey)
            return
        }
        // #55 live gate at publication: never publish/ring a call the
        // engine no longer holds live (cancelled/answered-elsewhere race).
        // Both production engines insert their live entry before invoking
        // this callback, so a genuine INVITE passes; an engine present but
        // unable to prove liveness fails closed.
        val eng = engine
        if (eng != null && !eng.isLiveIncomingCall(callKey)) {
            onSipLog("Incoming SIP declined: engine no longer holds call live")
            engine?.decline(callKey)
            return
        }
        // #59 fix-4: incoming second call stays busy-declined (byte-identical behavior).
        // #449: a live cellular leg also makes SIP busy (never two active transports).
        // A silenced call that still rings unheard does not make the line busy.
        val quietSip = _sipActiveCall.value?.takeIf { it.ringsQuietly && it.callId != callKey }
        if (SipCallGuards.isBusyForIncoming(
                sipActiveExists = _sipActiveCall.value != quietSip || _sipSecondaryLeg.value != null,
                crossTransportActiveExists =
                    cellularCallManager.snapshot.value.primary?.ringsQuietly == false
            )
        ) {
            onSipLog("Incoming SIP declined: busy (another call present)")
            endedSipCallKeys.add(callKey) // A repeated callback must not log it twice.
            engine?.decline(callKey, busy = true)
            recordBusyDeclinedCall(accountId, number, name, hasDisplayName, accountSnapshot)
            return
        }
        // #49: with an engine-pinned snapshot, identity/policy/enabled all
        // come from the INVITE-time pin — never a repository re-read, so an
        // account edited/disabled after syncAccounts cannot diverge the
        // displayed line from the enforced pin. Legacy path (no snapshot)
        // keeps the repository read/gate.
        val account = if (accountSnapshot == null) sipAccountRepository.getAccount(accountId) else null
        val usableAtPin = accountSnapshot?.enabledAtPin
            ?: SipCallGuards.canAcceptIncoming(accountId, account?.enabled ?: false)
        if (!usableAtPin) {
            engine?.decline(callKey)
            onSipLog("Incoming SIP rejected: account not usable")
            return
        }
        // Fail open: a screening error must never cost the user the call.
        val screened = runCatching { screenSipCall(number, name, accountId) }
            .onFailure { onSipLog("Screening failed, call rings: ${it.javaClass.simpleName}") }
            .getOrDefault(ScreeningDecision.AllowRing)
        val step = sipIncomingStep(screened, quietSip != null)
        if (step is SipIncomingStep.LeaveUnanswered) {
            // The engine has already answered 180 Ringing and ends the call itself when
            // nobody answers, so the caller hears ringing and voicemail works.
            // RFC 3261 section 13.3.1.1: "If the UAS is not able to answer the invitation
            // immediately, it can choose to indicate some kind of progress to the UAC".
            // Never published: the line stays free, and onCallEnded ignores the unknown key.
            val silencedReason = step.reason
            onSipLog("Incoming SIP silenced by screening: $silencedReason")
            recordSilencedSipCall(
                remoteNumber = number,
                remoteName = name.ifBlank { number },
                accountId = accountId,
                accountLabel = accountSnapshot?.lineLabel ?: account?.effectiveLabel.orEmpty(),
                reason = silencedReason,
            )
            return
        }
        if (step is SipIncomingStep.Refuse) {
            val blockReason = step.reason
            onSipLog("Incoming SIP blocked by screening: $blockReason")
            // 486, not 603: this block speaks for this phone only, and the same
            // number may ring other people's phones.
            // RFC 3261 section 21.6.2, 603 Decline: "This status response is returned
            // only if the client knows that no other end point will answer the request."
            // Section 16.7 step 5: on a 6xx "the stateful proxy SHOULD cancel all client
            // pending transactions". Section 21.4.24, 486 Busy Here: the callee is
            // "not willing or able to take additional calls at this end system".
            engine?.decline(callKey, busy = true)
            callLogRepository.addSipCallRecord(
                remoteNumber = number,
                remoteName = name.ifBlank { number },
                accountId = accountId,
                accountLabel = accountSnapshot?.lineLabel ?: account?.effectiveLabel.orEmpty(),
                direction = CallDirection.BLOCKED,
                timestampMs = System.currentTimeMillis(),
                durationSec = 0L,
                blockReason = blockReason,
            )
            return
        }
        val callInfo = UnifiedCallInfo(
            callId = callKey,
            transportType = CallTransportType.SIP,
            lineId = if (accountId.isNotBlank()) CallLineId.Sip(accountId) else null,
            lineLabel = accountSnapshot?.lineLabel ?: account?.effectiveLabel ?: "SIP",
            remoteNumber = number,
            remoteName = name.ifBlank { number },
            nameSource = when {
                hasDisplayName && name.isNotBlank() -> CallerNameSource.SIP_FROM
                name.isNotBlank() || number.isNotBlank() -> CallerNameSource.NUMBER
                else -> CallerNameSource.UNKNOWN
            },
            isIncoming = true,
            phase = CallPhase.INCOMING,
            availableRoutes = engine?.availableRoutes() ?: setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER),
            availableCaptureRoutes = engine?.availableCaptureRoutes() ?: setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER),
            detailBadge = accountSnapshot?.transportLabel ?: account?.transport?.label ?: "SIP",
            spamListName = spamWarning(appContext, SipCaller.phoneNumber(number), listOf(RingAccountKeys.sip(accountId)), region = null),
            // #50: seed negotiated-unknown (NONE), never desired config
            // (the #49 snapshot carries the pinned DESIRED mode for policy;
            // this field is negotiated state, overwritten only on Forward).
            mediaEncryption = SipMediaEncryption.NONE,
            signalingEncrypted = (accountSnapshot?.transportLabel ?: account?.transport?.label) ==
                SipTransport.TLS.label,
            isVideoCall = hasVideoOffer,
            incomingVideoOffer = hasVideoOffer,
            canSwitchCamera = engine?.canSwitchCamera() ?: false,
            engineCanHold = engine?.canHold() ?: false, // #57: capability pre-gate
            // #49: pin the audio-only verdict from the same INVITE snapshot
            // as the identity/policy; null only on the legacy no-snapshot path.
            pinnedAudioOnlyProvider = SipCallTransitions.incomingPinnedAudioOnlyProvider(accountSnapshot),
            // #750 Part B: pin video permission from the same INVITE snapshot
            // (legacy no-snapshot path falls back to the repository read).
            videoEnabled = accountSnapshot?.videoEnabled ?: account?.videoEnabled ?: false,
            screening = (step as? SipIncomingStep.Publish)?.note
        )
        if (quietSip != null) leaveQuietSipCall(quietSip)
        _sipActiveCall.value = callInfo
        // #49 fix: record the INVITE pins once, before any slot can be lost.
        publishedSipCallPins[callKey] = callInfo
        if (!SipForegroundService.start(appContext)) {
            Log.w(TAG, "fgs_start_denied state=incoming")
        }
        // #845 lab: an armed lab account must not ring or vibrate. The
        // notification channel is silenced in SipForegroundService as well;
        // this guard covers the glyph/vibration path. The incoming screen
        // still shows (silence, not suppression of the call).
        if (LabAudioPolicy.incomingRingSuppressed(LabAudioRegistry.isArmedFor(accountId))) {
            Log.i(TAG, "lab_audio_ring_suppressed account=$accountId where=glyph")
        } else if (!callInfo.ringsQuietly) {
            glyphManager.startIncomingRing(settingsRepository.isNothingGlyphEnabled())
        }

        // #834: preload the caption model as early as the INVITE allows. The
        // ringing callback only exists for OUTGOING calls, so an incoming call
        // would otherwise start the multi-second model load at answer time and
        // lose the first seconds of speech.
        prepareCaptionPipeline(callKey)

        // #1402: tell Telecom about the call BEFORE posting the notice or
        // launching the call screen. The CallStyle exemption from
        // POST_NOTIFICATIONS and the background-launch exemption both need
        // Telecom to already hold this app's ringing connection; posting
        // first got the notice suppressed ("by user request") even on
        // Android 13 with a self-managed connection. Telecom may answer
        // with onShowIncomingCallUi, which shows the same UI once (guarded
        // by incomingSipUiShownForCallId); on failure the call below shows
        // it directly instead.
        val reported = sipTelecomHelper.reportIncomingSipCall(callKey, number, accountId, callInfo.remoteName)
        showSipIncomingCallUi(callKey)
        onSipLog("Incoming SIP (video=$hasVideoOffer, telecom=$reported)")
        // ES-PEI23 SIP-REPAIR: fire-and-forget ScamCallCheck lookup for this
        // ringing callId, deferred OFF the engine callback thread by
        // [armSipScamCheckLookup]. publish/FGS/glyph/caption/incoming UI/
        // Telecom report above are all emitted BEFORE the arm, so they never
        // wait on budget or identity; the arm itself only captures the identity
        // inputs, enqueues the deferred capture and returns immediately (the
        // capture worker resolves LookupBudget.within / result.get off-thread;
        // the capture future is never joined on the callback/UI thread). The
        // continuation gate rechecks ringing + current line/digits + consent +
        // capture token before any start, and the facade fetch rechecks
        // generation + consent + ringing + current line/digits + token
        // immediately before the GET, so answer/end/revoke during the deferred
        // capture leave zero GET and no stale verdict.
        val sccLineKey = if (accountId.isNotBlank()) RingAccountKeys.sip(accountId) else null
        val sccConsented = ScamCallCheckLineConsent.forLine(
            sccLineKey, settingsRepository.current.screeningConfig
        ) == LineLookupConsent.ENABLED
        // ES-PEI23 obs3: subscribed spam-list rules naming this caller, so the
        // lookup skip class refuses spam-listed callers even under Warn consent.
        val spamListRules = runCatching {
            spamListHits(SipCaller.phoneNumber(number), null, homeCountry(appContext)).map { it.rule }
        }.getOrNull()
        // ES958 SIP-REPAIR: one trusted home snapshot for the lookup digits and
        // both contact reads - never two Telephony reads that can disagree
        // (roaming/locale fallback while the SIM answers later). An unknown or
        // unclear country (roaming-network or language fallback) sends nothing.
        // Ordinary screening keeps its own country-less read.
        val sipHome = clearLookupHomeCountry(appContext)
        // #958: require every SIM country to be readable for contact matching;
        // missing/unreadable SIM countries fail closed (no lookup).
        val simCountries = simLookupHomeCountries(appContext)
        runCatching {
            armSipScamCheckLookup(
                callKey = callKey,
                number = number,
                name = name,
                sccLineKey = sccLineKey,
                sccConsented = sccConsented && spamListRules != null && sipHome != null && simCountries != null,
                capturedLine = if (accountId.isNotBlank()) CallLineId.Sip(accountId) else null,
                capturedDigits = SipCaller.phoneNumber(number),
                capturedHome = sipHome,
                capturedAfterEmergency = settingsRepository.isAfterEmergencyCall(),
                consentNow = {
                    ScamCallCheckLineConsent.forLine(sccLineKey, settingsRepository.current.screeningConfig)
                },
                configNow = { settingsRepository.current.screeningConfig },
                legActive = { _sipActiveCall.value },
                legSecondary = { _sipSecondaryLeg.value },
                resolveIdentity = { number ->
                    val home = sipHome
                    // Unknown or unclear country: the contact read cannot be
                    // trusted, so the lookup sends nothing for this caller.
                    if (home == null) CallerIdentity.LookupError
                    // #958: check contacts with every SIM country. Any match cancels
                    // lookup; any unreadable/missing country fails closed (sends nothing).
                    else screeningIdentityAcrossSimCountries(appContext, number)
                },
                gens = sipSccCaptureGens,
                executor = sipSccCaptureExecutor,
                spamListRules = spamListRules.orEmpty(),
                currentSpamListRules = {
                    spamListHits(SipCaller.phoneNumber(number), null, homeCountry(appContext))
                        .map { it.rule }
                },
                addressHidden = addressHidden,
            )
        }
    }

    /**
     * Gives up the silenced [quiet] call so that a wanted one can ring. It is not
     * declined: the engine keeps it ringing unanswered, so voicemail still works.
     * RFC 3261 section 13.3.1.1: "If the UAS is not able to answer the invitation
     * immediately, it can choose to indicate some kind of progress to the UAC".
     */
    private fun leaveQuietSipCall(quiet: UnifiedCallInfo) {
        val key = quiet.callId
        sipConnections.remove(key)?.markDisconnected(DisconnectCause.MISSED)
        SipForegroundService.clearCallNotification(appContext)
        incomingSipUiShownForCallId = null
        val accountId = (quiet.lineId as? CallLineId.Sip)?.accountId.orEmpty()
        SipForegroundService.showMissedCallNotification(
            appContext,
            quiet.lineLabel,
            callerNumber = quiet.remoteNumber,
            sentName = quiet.remoteName.takeIf { quiet.nameSource == CallerNameSource.SIP_FROM },
            accountKey = accountId.takeIf { it.isNotBlank() }?.let(RingAccountKeys::sip),
            quiet = true
        )
        val timestampMs = System.currentTimeMillis()
        recordSilencedSipCall(
            remoteNumber = quiet.remoteNumber,
            remoteName = quiet.remoteName,
            accountId = accountId,
            accountLabel = quiet.lineLabel,
            reason = quiet.silencedReason(CallDirection.MISSED),
            timestampMs = timestampMs,
            nameSource = quiet.nameSource,
            transcriptFuture = stopCaptionPipeline(key),
        )
    }

    /**
     * The user dials while a SIP call rings unheard: that call gives way, as it does
     * for a wanted incoming call. A failure here must never stop the dial.
     */
    private fun leaveQuietSipCallToDial() {
        val quiet = _sipActiveCall.value?.takeIf { it.ringsQuietly } ?: return
        runCatching { leaveQuietSipCall(quiet) }
            .onFailure { Log.w(TAG, "leave_quiet_sip_failed category=${it.javaClass.simpleName}") }
        _sipActiveCall.value = null
    }

    /** The Recents row of a call that screening silenced and the app no longer shows. */
    private fun recordSilencedSipCall(
        remoteNumber: String,
        remoteName: String,
        accountId: String,
        accountLabel: String,
        reason: RejectReason?,
        timestampMs: Long = System.currentTimeMillis(),
        nameSource: CallerNameSource = CallerNameSource.UNKNOWN,
        transcriptFuture: CompletableFuture<ClosedTranscript?>? = null,
    ) {
        callLogRepository.addSipCallRecord(
            remoteNumber = remoteNumber,
            remoteName = remoteName,
            accountId = accountId,
            accountLabel = accountLabel,
            direction = CallDirection.MISSED,
            timestampMs = timestampMs,
            durationSec = 0L,
            nameSource = nameSource,
            transcriptFuture = transcriptFuture,
            blockReason = reason,
        )
    }

    /**
     * #1057: a caller who was told "busy" leaves a trace: a missed call, or a
     * blocked one if the rules would have refused it anyway.
     *
     * It does not wait beside the first call: a second SIP call, or one that
     * comes while a SIM call rings or is up, is refused as busy by our own
     * choice (SipCallGuards.isBusyForIncoming, #449).
     */
    private fun recordBusyDeclinedCall(
        accountId: String,
        number: String,
        name: String,
        hasDisplayName: Boolean,
        accountSnapshot: IncomingAccountSnapshot?
    ) {
        recordBusyDeclinedCallInternal(accountId, number, name, hasDisplayName, accountSnapshot, dedupeCallId = null)
    }

    /**
     * #1371: same as [recordBusyDeclinedCall] but deduped by SIP Call-ID so a
     * lib-early-refusal report and any other path cannot record the same
     * refused INVITE twice (retransmissions share Call-ID).
     */
    private fun recordBusyDeclinedCallInternal(
        accountId: String,
        number: String,
        name: String,
        hasDisplayName: Boolean,
        accountSnapshot: IncomingAccountSnapshot?,
        dedupeCallId: String?
    ) {
        val dedupeKey = dedupeCallId?.takeIf { it.isNotBlank() }
        if (dedupeKey != null && !recordedBusyDeclinedCallIds.add(dedupeKey)) return
        val account = if (accountSnapshot == null) sipAccountRepository.getAccount(accountId) else null
        val usable = accountSnapshot?.enabledAtPin
            ?: SipCallGuards.canAcceptIncoming(accountId, account?.enabled ?: false)
        if (!usable) return
        val lineLabel = accountSnapshot?.lineLabel ?: account?.effectiveLabel ?: "SIP"
        val caller = name.ifBlank { number }.ifBlank { appContext.getString(R.string.history_unknown) }
        // Decision matrix: only true refusals (Reject/SilentReject) record BLOCKED
        // with no notice. Apply WARN/TONE keep an ordinary missed trace + notice;
        // SILENT_NOTIFY records the reason but still notifies; SILENT records the
        // reason silently. Fail-open (exception) keeps the missed trace + notice.
        recordBusyDeclinedCallRow(
            accountId = accountId,
            number = number,
            name = name,
            hasDisplayName = hasDisplayName,
            caller = caller,
            lineLabel = lineLabel,
            accountKey = accountId.takeIf { it.isNotBlank() }?.let(RingAccountKeys::sip),
        )
    }

    /**
     * #1371/#1057 decision matrix shared by every refused-call recording: the
     * screening rules decide BLOCKED-without-notice vs missed-with-notice, and
     * the block list applies regardless of which line (empty accountId still
     * screens the number). [accountKey] selects the line for the notice; null
     * keeps the notice line-neutral.
     */
    private fun recordBusyDeclinedCallRow(
        accountId: String,
        number: String,
        name: String,
        hasDisplayName: Boolean,
        caller: String,
        lineLabel: String,
        accountKey: String?,
    ) {
        val decision = runCatching { screenSipCall(number, name, accountId) }
            .onFailure { onSipLog("Screening failed, busy call kept as missed: ${it.javaClass.simpleName}") }
            .getOrNull()
        val blockReason = when (decision) {
            is ScreeningDecision.Reject -> decision.reason
            is ScreeningDecision.SilentReject -> decision.reason
            is ScreeningDecision.Apply -> decision.reason.takeIf { decision.action.isSilent }
            else -> null
        }
        val direction = if (decision is ScreeningDecision.Reject ||
            decision is ScreeningDecision.SilentReject
        ) {
            CallDirection.BLOCKED
        } else {
            CallDirection.MISSED
        }
        val notifyMissed = when (decision) {
            is ScreeningDecision.Reject, is ScreeningDecision.SilentReject -> false
            is ScreeningDecision.Apply -> decision.action != CallAction.SILENT
            else -> true
        }
        callLogRepository.addSipCallRecord(
            remoteNumber = number,
            remoteName = caller,
            accountId = accountId,
            accountLabel = lineLabel,
            direction = direction,
            timestampMs = System.currentTimeMillis(),
            durationSec = 0L,
            nameSource = if (hasDisplayName && name.isNotBlank()) CallerNameSource.SIP_FROM else CallerNameSource.NUMBER,
            blockReason = blockReason,
        )
        if (notifyMissed) {
            SipForegroundService.showMissedCallNotification(
                appContext,
                lineLabel,
                callerNumber = number,
                sentName = name.takeIf { hasDisplayName },
                accountKey = accountKey,
                duringCall = true
            )
        }
    }

    /**
     * Issue #49: an incoming SIP call was refused before binding because its
     * local identity was ambiguous/unresolved (or the account is gone). No
     * account was chosen. Make the refusal visible: unconditional log plus a
     * history row with no account, instead of the previous silent decline.
     */
    /**
     * SIP never passes through Android's call screening (that covers only calls
     * Telecom itself rings), so the same rules are applied here before ringing.
     */
    /**
     * SIP never passes through Android's call screening (that covers only calls
     * Telecom itself rings), so the same rules are applied here before ringing.
     */
    private fun screenSipCall(address: String, displayName: String, accountId: String): ScreeningDecision {
        // The user's own block list applies even while screening is off.
        val config = settingsRepository.current.screeningConfig
        if (!config.enabled && config.explicitDeny.isEmpty()) return ScreeningDecision.AllowRing
        // The call may have started the app: a short wait for the spam lists, then ring anyway.
        if (config.enabled) EvenStevenApp.instance.spamLists.awaitLoaded(SIP_LIST_WAIT_MS)
        val lookups = LookupBudget()
        return EvenStevenApp.instance.screeningCoordinator.decideSip(
            SipCaller.incomingCall(
                address = address,
                displayName = displayName,
                // The block list alone needs no contacts, so no lookup delays the call.
                identityOf = {
                    if (config.enabled) {
                        lookups.within(CallerIdentity.LookupError) { screeningIdentity(appContext, it) }
                    } else {
                        CallerIdentity.ContactsUnavailable
                    }
                },
                homeCountry = null, // SIP accounts carry no trusted numbering region.
                afterEmergencyCall = settingsRepository.isAfterEmergencyCall(),
                recentlyDialled = {
                    config.enabled && lookups.within(true) { callLogRepository.wasRecentlyDialled(it, region = null) }
                },
            ).let { call ->
                if (config.enabled) call.copy(spamLists = spamListHits(call.number, call.homeCountry, homeCountry(appContext)).map { it.rule }) else call
             },
            RingAccountKeys.sip(accountId),
            phoneCountry = homeCountry(appContext),
        )
    }

    override fun onIncomingRejected(
        callKey: String,
        number: String,
        name: String,
        tier: String,
        candidates: Int
    ) {
        if (tier == EncryptionGuard.REJECTED_UNPROTECTED_OFFER) {
            // Issue #50: say why the call never rang.
            onSipLog("Incoming SIP refused: line requires encryption, caller offered none")
            // Already refused, so this lookup delays no ringing (#1489).
            val peer = PeerIdentity.of(ContactNames.nameFor(appContext, number), name, number)
            _lastCallError.value = StrictErrorState(
                message = listOfNotNull(
                    appContext.getString(
                        R.string.sip_incoming_unencrypted_refused,
                        peer.title ?: appContext.getString(R.string.history_unknown)
                    ),
                    appContext.callerIdLine(peer)
                ).joinToString("\n")
            )
        } else {
            onSipLog("Incoming SIP refused: $tier local account (candidates=$candidates)")
        }
        callLogRepository.addSipCallRecord(
            remoteNumber = number,
            remoteName = name.ifBlank { number },
            accountId = "",
            accountLabel = "SIP",
            direction = CallDirection.MISSED,
            timestampMs = System.currentTimeMillis(),
            durationSec = 0L
        )
    }

    /**
<     * #1371: the stack refused an incoming INVITE before it ever surfaced as a
     * live call (no IncomingReceived -> no onIncomingCall). This happens when
     * liblinphone declines a second call as busy/duplicated (486) before
     * creating a Call object. Record it as a missed/blocked call with the same
     * decision matrix as a normal busy decline; never fabricate a number.
     *
     * Dedupe by SIP Call-ID: retransmissions share it, and the control path
     * (onIncomingCall busy decline) cannot produce this callback (it requires
     * no IncomingReceived), but we still guard against double delivery.
     */
    override fun onIncomingCallRefusedBeforeNotify(
        callId: String,
        accountId: String,
        number: String,
        name: String,
        hasDisplayName: Boolean,
        accountSnapshot: IncomingAccountSnapshot?
    ) {
        // Only refused-before-notify reports reach this hook (engine filters to
        // EarlyAborted Incoming refusals: busy class Busy/486 always, widened
        // NotAcceptable/488 only while another call is live). Record even though
        // there was no IncomingReceived; do not widen the refusal set.
        if (callId.isBlank()) return
        if (callId in recordedBusyDeclinedCallIds) return
        // no raw call identifier in logs
        onSipLog("Incoming SIP early-refused (busy, before notify)")
        val account = if (accountSnapshot == null) sipAccountRepository.getAccount(accountId) else null
        val usable = accountSnapshot?.enabledAtPin
            ?: SipCallGuards.canAcceptIncoming(accountId, account?.enabled ?: false)
        if (!usable) {
            // Disabled/off account: record nothing (same as busy-decline path).
            val accountKnownButOff = (accountSnapshot != null && !accountSnapshot.enabledAtPin) || account != null
            if (accountKnownButOff) return
            // Truly unbindable: no account could be named, but the refused call
            // must still leave its trace whoever calls. Same decision matrix as
            // any refused call (the block list applies regardless of account),
            // neutral SIP line and no account key; dedupe by callId first.
            if (!recordedBusyDeclinedCallIds.add(callId)) return
            recordBusyDeclinedCallRow(
                accountId = "",
                number = number,
                name = name,
                hasDisplayName = hasDisplayName,
                caller = name.ifBlank { number }.ifBlank { appContext.getString(R.string.history_unknown) },
                lineLabel = "SIP",
                accountKey = null,
            )
            return
        }
        recordBusyDeclinedCallInternal(
            accountId = accountId,
            number = number,
            name = name,
            hasDisplayName = hasDisplayName,
            accountSnapshot = accountSnapshot,
            dedupeCallId = callId
        )
    }

    /**
     * #1371: the engine refused an incoming INVITE before it became
     * [onIncomingCall] (a second call from the same endpoint was folded into
     * the live call, or the SDK wrapper had a blank Call-ID with a reused
     * pointer). The coordinator never sees IncomingReceived, so route the
     * refusal through the same proven busy-decline bookkeeping: one Recents
     * row + the per-caller missed notice (silent while a call is up).
     * The engine has already declined the INVITE; nothing is published as a
     * call and no second key is added to the active-call slot.
     */
    override fun onIncomingCallSuppressed(
        callKey: String,
        accountId: String,
        number: String,
        name: String,
        hasVideoOffer: Boolean,
        hasDisplayName: Boolean,
        accountSnapshot: IncomingAccountSnapshot?,
        reason: String
    ) {
        onSipLog("Incoming SIP suppressed by engine; refused busy kept as missed")
        recordBusyDeclinedCall(accountId, number, name, hasDisplayName, accountSnapshot)
    }

    override fun onCallRinging(callKey: String, earlyMedia: Boolean) {
        // #833 item 1: provisional observation tracking (180 Ringing /
        // early media 183). 100 Trying alone emits no callback - absence is
        // honest "no ringing/early-media observed". No raw SIP text logged.
        noteProvisional(callKey, earlyMedia)
        val secondary = _sipSecondaryLeg.value
        val current = if (secondary?.callId == callKey) secondary else _sipActiveCall.value
        val result = SipCallTransitions.ringing(current, callKey, earlyMedia)
        if (result.stopRingback) {
            // Remote PBX is playing early media audio; stop local custom ringback to prevent clash
            CustomRingbackManager.stop()
        }
        result.info?.let { updated ->
            // #50 early media: far-end media flowing before the answer replaces
            // CHECKING with the negotiated outcome, stickily, pre-answer only.
            val flagged = if (earlyMedia && updated.connectedAtMs == 0L &&
                updated.phase != CallPhase.ACTIVE && updated.phase != CallPhase.ON_HOLD
            ) updated.copy(earlyMediaFlowing = true) else updated
            if (secondary?.callId == callKey) _sipSecondaryLeg.value = flagged else _sipActiveCall.value = flagged
        }
        // #834: preload the caption model while the call is still ringing
        // (the load takes seconds - never start it mid-speech).
        prepareCaptionPipeline(callKey)
        // #833 90s no-answer (Shri 27 Dec): the ringing limit starts at ringing
        // (180 Ringing), never when the user taps Call and never on early media
        // alone; early media (183 with audio) stands the watchdog down so a
        // call already playing far-end media is never cut off.
        if (earlyMedia) earlyMediaStandDown(callKey) else armRingingLimit(callKey)
    }

    override fun onCallConnected(callKey: String, codecName: String) {
        // #833 90s no-answer: an answer stands the ringing limit down at once -
        // the app never cuts an answered call.
        standDownRingingLimit(callKey)
        val secondary = _sipSecondaryLeg.value
        val isSecondary = secondary?.callId == callKey
        var info = if (isSecondary) secondary else _sipActiveCall.value
        if (info == null) {
            // #840: the slot was lost over a still-live engine leg - recover the
            // snapshot from the tracked connection instead of dropping the
            // connect (dropping leaves the UI blank and the leg orphaned).
            info = rebuildSipCallInfo(callKey)
        }
        info ?: return
        val updated = SipCallTransitions.connected(
            current = info,
            callKey = callKey,
            codecName = codecName,
            nowMs = System.currentTimeMillis(),
            elapsedNowMs = SystemClock.elapsedRealtime(),
            audioRoute = engine?.currentRoute(callKey) ?: info.audioRoute,
            availableRoutes = engine?.availableRoutes() ?: info.availableRoutes,
            availableCaptureRoutes = engine?.availableCaptureRoutes() ?: info.availableCaptureRoutes
        ) ?: return
        // #851 Telemetry 2: the call is in flight from here; trace it before
        // anything can end it. Fire and forget, never into the call path.
        callLogRepository.traceSipCallConnect(
            callId = callKey,
            remoteNumber = info.remoteNumber,
            remoteName = info.remoteName,
            accountId = (info.lineId as? CallLineId.Sip)?.accountId ?: "",
            accountLabel = info.lineLabel,
            direction = if (info.isIncoming) CallDirection.INCOMING else CallDirection.OUTGOING,
            nameSource = info.nameSource,
            isIncoming = info.isIncoming,
            connectedAtMs = updated.connectedAtMs,
        )
        // Issue #1262: local video connected on this account - a previous media
        // rejection no longer describes the line, stop hiding video offers.
        if (updated.isVideoCall && updated.localVideoEnabled) {
            (info.lineId as? CallLineId.Sip)?.accountId?.takeIf { it.isNotBlank() }
                ?.let(::liftVideoRefusedAccount)
        }
        CustomRingbackManager.stop()
        if (info.connectedAtMs <= 0L && !updated.isOnHold && !updated.holdPending) {
            glyphManager.onCallConnected(settingsRepository.isNothingGlyphEnabled())
            sipConnections[callKey]?.setActive()
        }
        // #834: start the captions pipeline when captions (product) or the
        // debug WAV tap is on. Off by default: no pipeline, no threads, no I/O.
        if (settingsRepository.isCaptionsEnabled() || settingsRepository.isTranscriptTapEnabled()) {
            startCaptionPipeline(callKey)
        }
        if (isSecondary) {
            _sipSecondaryLeg.value = updated
            // Keep primary notification/state authoritative; secondary is surfaced via composer only.
            // The engine silence timer is global: a connecting secondary can be
            // the emergency leg (or stop being one), so recompute it here too.
            engine?.let { updateEngineSilenceHangup(it) }
            // #1238: a connecting secondary is the talking call while the
            // front call sits on hold — it must become the front slot so the
            // large display, End call, Hold and Mute all act on it.
            maybePromoteSecondary(updated)
        } else {
            _sipActiveCall.value = updated
            // #1238 repair: the front leg connected while still held (or a
            // late connect after the secondary already talks) must re-point
            // the front slot at the talking leg the same way; when it does,
            // the promotion already notified and watchdogged the new front.
            val promoted = _sipSecondaryLeg.value?.let { maybePromoteSecondary(it) } == true
            if (!promoted) {
                SipForegroundService.showOngoingCallNotification(appContext, updated)
                // #754: media may now be expected; the watchdog itself pauses on
                // hold and on every non-ACTIVE phase.
                startMediaWatchdog(callKey)
            }
            startBluetoothHeadsetNoticeTick()
        }
    }

    /**
     * #833 item 5: publish the no-final-response timeout class into the
     * coordinator failure slot when detection fires. Existing #532 flows are
     * untouched; this only adds the honest class publish, exactly once per
     * end (paths are exclusive; [gate] holds endSummaryTarget's gating
     * pattern captured before cleanup). Identity stays out of the chain.
     */
    /** #833 carry: INVITE-start to now elapsed ms for the no-final class, 0L when untracked. */
    private fun sipWaitMs(callKey: String): Long {
        val tracking = sipProvisional[callKey] ?: return 0L
        val inviteStart = tracking.inviteStartAtMs
        if (inviteStart <= 0L) return 0L
        val endedElapsed = SystemClock.elapsedRealtime()
        return if (endedElapsed >= inviteStart) endedElapsed - inviteStart else 0L
    }

    /**
     * #833 carry (b-fix3 defect 4): serializes the classification's failure
     * snapshot (v=1, nulls omitted) into the SIP history row's cause column so
     * the read-side decode ([CallFailureJoin.decodeFailureSnapshot]) restores
     * [UnifiedCallRecord.failureFields]/[failureVerbatim] for the Recents
     * FAILED row (reason main + code small, same layout as the dialog).
     * Null when the call did not fail: legacy NULL cause rows decode exactly
     * as before.
     */
    private fun failureSnapshotJson(
        fields: org.evensteven.phone.model.CallFailureFields?,
        verbatim: String?
    ): String? {
        val f = fields ?: return null
        return org.json.JSONObject().apply {
            put("v", 1)
            put("telecomCode", f.telecomCode)
            f.telecomLabel?.let { put("telecomLabel", it) }
            f.telecomDescription?.let { put("telecomDescription", it) }
            f.telecomReason?.let { put("telecomReason", it) }
            f.telephonyCause?.let { put("telephonyCause", it) }
            put("telephonyCauseDefaulted", f.telephonyCauseDefaulted)
            f.preciseCause?.let { put("preciseCause", it) }
            put("preciseCauseDefaulted", f.preciseCauseDefaulted)
            f.imsCode?.let { put("imsCode", it) }
            f.imsExtra?.let { put("imsExtra", it) }
            f.imsExtraText?.let { put("imsExtraText", it) }
            put("imsAbsent", f.imsAbsent)
            f.sipStatus?.let { put("sipStatus", it) }
            f.sipPhrase?.let { put("sipPhrase", it) }
            f.sipReasonProtocol?.let { put("sipReasonProtocol", it) }
            f.sipReasonCause?.let { put("sipReasonCause", it) }
            f.sipReasonText?.let { put("sipReasonText", it) }
            put("provisionalOnly", f.provisionalOnly)
            f.classKey?.let { put("classKey", it) }
            put("endedAtMs", f.endedAtMs)
            put("isIncoming", f.isIncoming)
            put("neverConnected", f.neverConnected)
            if (verbatim != null) put("failureVerbatim", verbatim)
        }.toString()
    }

    private fun publishNoFinalResponseClass(
        callKey: String,
        info: UnifiedCallInfo?,
        reason: String,
        gate: Boolean,
        locallyEnded: Boolean,
        mediaLostEnd: Boolean,
    ) {
        val tracking = sipProvisional[callKey]

        // Compute the class from a local copy before removing the entry,
        // so the entry is always removed unconditionally and the leak is prevented.
        val codes = tracking?.provisionalCodes?.toList() ?: emptyList()
        val inviteStart = tracking?.inviteStartAtMs ?: 0L
        val endedElapsed = SystemClock.elapsedRealtime()
        val waitMs = if (inviteStart > 0L && endedElapsed >= inviteStart) endedElapsed - inviteStart else 0L
        val klass = SipCallTransitions.noFinalResponseClass(codes, waitMs)

        // Remove the entry unconditionally to prevent sipProvisional leak
        // (entries would otherwise accumulate and trimProvisional could evict active-call entries).
        sipProvisional.remove(callKey)

        // Report only for provisional-only ends that truly need retry.
        if (gate && SipCallTransitions.isProvisionalOnlyEnd(info, reason, locallyEnded, mediaLostEnd)) {
            reportCallFailure(
                SipCallTransitions.causeChainForNoFinalResponse(klass, endedAtMs = System.currentTimeMillis()),
                info?.let(::failedCallTargetOf)
            )
        }
    }

    // #1241: unanswered incoming ends held inside the own-network-loss grace.
    private val pendingGraceIncomingEnds = mutableMapOf<String, String>()

    /** #1241: holds a loss-driven unanswered-incoming end inside the grace. */
    private fun holdIncomingEndUnderGrace(callKey: String, reason: String) {
        pendingGraceIncomingEnds[callKey] = reason
        onSipLog("incoming_end_held_own_network_grace")
        scope.launch {
            while (true) {
                val waitMs = OwnNetworkLossGrace.DEFAULT_WAIT_MS + 1_000L -
                    (SystemClock.elapsedRealtime() - ownNetworkLossGrace.lossInstantMs())
                        .coerceAtLeast(0L)
                delay(waitMs.coerceAtLeast(1_000L))
                // Peek, never remove-and-re-add: the entry must stay visible to
                // [onCallEnded] for the whole wait so a duplicate loss-driven
                // end is deduplicated against the pending grace instead of
                // re-holding or bypassing it (review #1488).
                val held = pendingGraceIncomingEnds[callKey] ?: return@launch
                if (ownNetworkLossGrace.expired(SystemClock.elapsedRealtime())) {
                    // The window expired with the loss still known: the end is owed.
                    // The entry must still be ours: an explicit hang-up that
                    // cancelled the pending end meanwhile wins and no late post.
                    if (pendingGraceIncomingEnds[callKey] !== held) return@launch
                    pendingGraceIncomingEnds.remove(callKey)
                    Handler(Looper.getMainLooper()).post { onCallEnded(callKey, held) }
                    return@launch
                }
                if (!ownNetworkLossGrace.isArmed()) return@launch // recovery cancelled it
                // Entry kept: wait again (a new loss re-arms the timer).
            }
        }
    }

    override fun onCallEnded(callKey: String, reason: String) {
        // Consume at callback entry so every end path, including untracked or
        // duplicate cleanup, releases the marker. Keep the snapshot for the
        // conn==null carry chain built later in this same callback.
        val appEndedRingingLimit = firedRingingLimitKeys.consume(callKey)
        // #833 90s no-answer: the network or the user ended first - the ringing
        // limit stands down and nothing changes for the wording.
        standDownRingingLimit(callKey)
        // #1241 own-network-loss grace: an unanswered incoming call whose
        // engine end is loss-driven waits inside the ~30 s grace window before
        // the app ends it. Explicit endings are never extended: a pending
        // local end (user hangup / decline) or a peer final response (remote
        // hangup / cancel / busy) processes at once; only transport-class or
        // generic engine ends defer, and recovery cancels the pending end.
        if (!pendingGraceIncomingEnds.containsKey(callKey) &&
            ownNetworkLossGrace.holdsEnd(SystemClock.elapsedRealtime())
        ) {
            val info = sipCallById(callKey)
            val pending = sipEnds.peek(callKey)
            val explicit = pending?.cause == DisconnectCause.LOCAL || pending?.cause == DisconnectCause.REJECTED
            val endReasonNow = SipEndReason.parse(reason)
            val lossDriven = !explicit &&
                (endReasonNow.code == null || endReasonNow.code == 0 ||
                    endReasonNow.code == 503 || endReasonNow.code == 408) &&
                !endReasonNow.isBusy
            if (info?.isIncoming == true && info.phase == CallPhase.INCOMING && lossDriven) {
                holdIncomingEndUnderGrace(callKey, reason)
                return
            }
        } else if (pendingGraceIncomingEnds.containsKey(callKey)) {
            // Review #1488: the grace already holds this call key. A duplicate
            // loss-driven end must never bypass the pending grace and finalize
            // before expiry (the containsKey guard above fell through to the
            // finalize path); it is deduplicated here and the pending coroutine
            // alone owns the owed end at expiry. Explicit endings are preserved:
            // a user hang-up / decline (or a peer final response / busy, never
            // deferred) processes at once and cancels the pending grace end so
            // it cannot fire late.
            val info = sipCallById(callKey)
            val pending = sipEnds.peek(callKey)
            val explicit = pending?.cause == DisconnectCause.LOCAL || pending?.cause == DisconnectCause.REJECTED
            val endReasonNow = SipEndReason.parse(reason)
            val lossDriven = !explicit &&
                (endReasonNow.code == null || endReasonNow.code == 0 ||
                    endReasonNow.code == 503 || endReasonNow.code == 408) &&
                !endReasonNow.isBusy
            if (lossDriven && info?.isIncoming == true && info.phase == CallPhase.INCOMING) {
                return // deduplicate: the pending grace end owns the termination
            }
            pendingGraceIncomingEnds.remove(callKey) // explicit: pending grace end cancelled
        }
        // #833 G2c repair E4: capture whether this key was already ended BEFORE
        // the tombstone add below, so a late/duplicate onCallEnded for an
        // already-cleared call stays silent (base :3117 null-safe skip). The
        // additive tombstone add itself is unchanged.
        val alreadyEnded = endedSipCallKeys.contains(callKey)
        if (callKey.isNotBlank()) endedSipCallKeys.add(callKey) // #55 tombstone.
        // #750 Part B follow-up: per-call follow-up state dies with the call.
        offerDeclineLatches.remove(callKey)
        // ES-PEI23 ENGINE RACE FIX: capture the ending call instance's per-call
        // capture token before it dies with the call - it fences the engine
        // endCall against id reuse by a new call instance.
        val endedToken = if (callKey.isNotBlank()) sipSccCaptureGens[callKey] ?: 0L else 0L
        runCatching { ScamCallCheckLookups.endCall(callKey, endedToken) } // ES-PEI23 call-scoped expiry
        if (callKey.isNotBlank()) sipSccCaptureGens.remove(callKey) // ES-PEI23 TOKEN-FOLD: the call instance's capture token dies with the call; tokens never reset/reused per key so removal+restart can never alias
        sipScamCarries.remove(callKey) // ES-PEI23 REVOCATION-FOLD: the stored verdict's carry dies with the call
        // #834: stop this call's captions pipeline (bounded drain runs on its
        // drain threads, never here); the finished transcript goes with the
        // call-history row written below.
        val transcriptFuture = stopCaptionPipeline(callKey)
        captionFinalizeFutures.remove(callKey)
        // #754: a pending local end may carry its own user-visible reason
        // ("connection lost") when the engine's ended text is generic.
        val pendingEnd = sipEnds.ended(callKey)
        val cause = pendingEnd?.cause ?: DisconnectCause.REMOTE
        // #833 R2: a platform/Telecom-caused disconnect is tagged platformEnd
        // by VoipConnectionService.onDisconnect when no app-initiated local end
        // is pending. It must not be suppressed as our own LOCAL hangup or as
        // media-loss ERROR, or the silent 120 s no-final class never reaches the UI.
        val platformEnd = pendingEnd?.platformEnd == true
        val localReasonText = pendingEnd?.reasonText ?: SipCallTransitions.engineLocalReasonText(reason)
        // #532: structured view of the engine's ended-reason text. Both
        // engines report code+phrase in it when they have one; it is null
        // for generic ends ("Call ended", "local hangup").
        val endReason = SipEndReason.parse(reason)
        // Issue #489: sanitized terminal reason for the debug ENDED event.
        recordDebugEndReason(callKey, cause, endReason.code)
        // #532: one-slot structured summary for the seen/events telemetry.
        // Only a callback matching the call the coordinator actually tracks
        // may update it: a late/duplicate end for an already-cleared call
        // would otherwise overwrite a newer summary with older facts (the
        // engines' tombstones are a mitigation, not our guarantee). The slot
        // is process-lifetime most-recent and is never cleared on a new
        // call; endedAtMs/endedElapsedMs let a consumer detect staleness.
        val locallyEnded = !platformEnd && (cause == DisconnectCause.LOCAL || cause == DisconnectCause.REJECTED)
        val endedInfo = SipCallTransitions.endSummaryTarget(
            callKey,
            _sipActiveCall.value,
            _sipSecondaryLeg.value,
        )
        // Issue #1262 (owner rule): a media-rejected outgoing video invite means
        // the line cannot do video; persist videoEnabled=false on the account so
        // every video offer surface hides until the settings switch turns video
        // back on or local video connects again on that account.
        if (!alreadyEnded &&
            SipCallTransitions.outgoingVideoInviteMediaRefused(endedInfo, reason, locallyEnded)
        ) {
            (endedInfo?.lineId as? CallLineId.Sip)?.accountId?.takeIf { it.isNotBlank() }
                ?.let(::recordVideoRefusedAccount)
        }
        // #833 item 5: media-lost local ends keep their existing lostText path
        // (never the timeout class). The publish gate is captured here, before
        // any cleanup, mirroring endSummaryTarget's gating pattern so a
        // late/duplicate end for an already-cleared call cannot overwrite a
        // newer failure slot value with older facts.
        val mediaLostEnd = !platformEnd && pendingEnd?.cause == DisconnectCause.ERROR
        // #1295: engine/PBX ended the call while the watchdog badge was
        // showing (no pending local end — a user hang-up always records
        // one). Preserve the media-lost reason for history/Telecom instead
        // of a plain OUTGOING row; the watchdog-confirmed path above keeps
        // its existing ERROR pending-end behaviour.
        val interruptedEngineEnd = SipCallTransitions.endedWhileInterrupted(
            hasPendingLocalEnd = pendingEnd != null,
            shownLabel = mediaInterruptedBadge.shownLabel(callKey),
            connectionLostLabel = appContext.getString(R.string.in_call_connection_lost),
        )
        val effectiveMediaLostEnd = mediaLostEnd || interruptedEngineEnd
        val effectiveLocalReasonText = if (interruptedEngineEnd) {
            appContext.getString(R.string.in_call_connection_lost)
        } else {
            localReasonText
        }
        if (interruptedEngineEnd) {
            onSipLog("sip_media_lost_engine_ended")
            val lostText = appContext.getString(R.string.in_call_connection_lost)
            scope.launch {
                runCatching { Toast.makeText(appContext, lostText, Toast.LENGTH_LONG).show() }
            }
        }
        val failureGate = endedInfo != null ||
            (_sipActiveCall.value?.isConference == true &&
                _sipActiveCall.value?.conferenceLegs?.any { it.callId == callKey } == true)
        if (endedInfo != null) {
            _lastSipEnd.value = SipCallTransitions.callEndSummary(
                info = endedInfo,
                reason = reason,
                locallyEnded = locallyEnded,
                endedAtMs = System.currentTimeMillis(),
                endedElapsedMs = SystemClock.elapsedRealtime(),
            )
        }
        // #34: a local UI/Telecom decline arrives as a pending REJECTED request;
        // thread it into history classification so a declined SIP call is not
        // recorded as missed. Peer cancel/timeout carry no local request.
        val endedCause = if (cause == DisconnectCause.REJECTED) {
            SipCallTransitions.EndedCause.LOCAL_DECLINE
        } else {
            SipCallTransitions.EndedCause.OTHER
        }
        // #532: a final SIP rejection fills Telecom's Label/Description/
        // Reason instead of an empty (REMOTE) cause. Generic ends keep the
        // old single-argument cause (unchanged presentation). The pure
        // builder holds the whole decision so it is host-testable, and it
        // gets the same locally-ended rule as the banner/redial below: our
        // own hangup can still carry the network's final response for it.
        // (locallyEnded is computed once, above, and also gates the summary.)
        val telecomText = SipCallTransitions.telecomDisconnectText(
            endReason, effectiveLocalReasonText, locallyEnded
        )
        // #833 G2c repair: carry seam. For outgoing calls whose connection was
        // never registered in sipConnections (conn==null paths:
        // bypassTelecomForEmergency initiateSipOutgoing(conn=null),
        // Telecom-rejected strict dial startPendingSipCall(pending,null),
        // onSipTelecomOutgoingRejected startPendingSipCall(pending,null) —
        // the makeCall callback guard `if (conn != null)` never inserts the key,
        // so sipConnections.remove(callKey) is null forever on base and
        // markDisconnected never runs), publish the busy chain here so the
        // failure surface is not silent. This is NOT an onCreated race: both
        // engines invoke onCreated synchronously inside makeCall (Linphone
        // OutgoingInvite.start publishes at :43 before return :45 inside
        // eng.makeCall before it returns the key :1292; Baresip returns
        // key?.also(onCreated) :1128), so sipConnections[id]=conn always precedes
        // any later onCallEnded for a makeCall-created outgoing call. The real
        // trigger is the deterministic conn==null never-registered paths above.
        var pendingEmergencyRetry: Triple<String, String, CallLineId>? = null
        val conn = sipConnections.remove(callKey)
        if (conn != null) {
            conn.markDisconnected(
                cause = cause,
                label = telecomText.label,
                description = telecomText.description,
                reason = telecomText.reason
            )
        } else if (pendingEnd == null && !alreadyEnded && endedInfo != null) {
            // Only a call we track can be a failed outgoing call: onCreated
            // tracks it before any end can arrive. An incoming call declined
            // before tracking (busy, account off, blocked by screening #957)
            // also ends here with its own 486 and must stay silent.
            // #833 G2c repair E3: mirror capture's null-for-non-final rule —
            // telecomDisconnectText label is null for non-final codes (100-299,
            // requires isFinalResponse 300..699), so sipStatus must be null there;
            // carry sipStatus = endReason.code.takeIf { endReason.isFinalResponse }.
            // #833 G2c repair E4: gated by alreadyEnded (captured before the
            // tombstone add above); late/duplicate ends for an already-cleared
            // key stay silent. Adapter at-most-once contract (SipEngine.kt
            // :67-70) remains the primary guarantee.
            // B1 repair: carry the Q.850 cause from the engine's raw Reason
            // header (RFC 3326 §2: Reason: Q.850;cause=<n>) exactly as the
            // VoipConnection label path does - echoed, never derived from
            // the SIP code (RFC 3398 §7.2.4.1 maps Q.850 to SIP; deriving
            // the reverse would invent a cause the network never stated).
            val q850Reason = parseReasonHeader(endReason.raw)
                ?.takeIf { it.protocol.equals("Q.850", ignoreCase = true) }
            val failureChain = CauseChain(
                telecomCode = cause,
                telecomLabel = telecomText.label,
                telecomDescription = telecomText.description,
                telecomReason = telecomText.reason,
                sipStatus = endReason.code.takeIf { endReason.isFinalResponse },
                sipReasonProtocol = q850Reason?.protocol,
                sipReasonCause = q850Reason?.cause,
                sipReasonText = q850Reason?.text,
                endedAtMs = System.currentTimeMillis(),
                // B2: direction/connected facts from the tracked call.
                isIncoming = endedInfo.isIncoming,
                neverConnected = endedInfo.connectedAtMs == 0L,
                // #833 fast-refusal capture: ringing evidence for an outgoing
                // never-connected refusal end (conn==null never-registered paths).
                lastProvisionalCodes = sipProvisional[callKey]?.provisionalCodes
                    ?.takeIf { !endedInfo.isIncoming && endedInfo.connectedAtMs == 0L }?.toList(),
                farSideRang = (sipProvisional[callKey]?.provisionalCodes
                    ?.any { it == 180 || it == 183 } == true) &&
                    !endedInfo.isIncoming && endedInfo.connectedAtMs == 0L,
                // #833 90s no-answer: the conn==null carry keeps the app-ended
                // flag so the wording stays honest on never-registered paths.
                appEndedRingingLimit = appEndedRingingLimit &&
                    !endedInfo.isIncoming && endedInfo.connectedAtMs == 0L
            )
            // Emergency later-failure: an outgoing, never-connected emergency
            // SIP call that was never tracked in sipConnections gets one retry
            // on the fail line after cleanup, or a single fallback publication.
            // The consumed set guarantees at most one retry per number.
            val candidate = CallRouter.extractEmergencyCandidate(endedInfo.remoteNumber)
            val isEmergency = candidate.isNotEmpty() &&
                emergencyDetector.isEmergencyNumber(candidate)
            val failLine = settingsRepository.current.emergencyLineFailLine
            if (isEmergency && mayRetryEmergencyAfterEnd(
                    isOutgoing = !endedInfo.isIncoming,
                    isEmergency = true,
                    locallyEnded = locallyEnded,
                    neverConnected = endedInfo.connectedAtMs == 0L,
                    attemptedLineId = endedInfo.lineId,
                    failLine = failLine,
                    alreadyRetried = emergencyRetryConsumed.contains(candidate)
                )
            ) {
                emergencyRetryConsumed.add(candidate)
                // Deferred to the exit points below: engine threads can call
                // onCallEnded off the main thread, so posting now could run
                // before the cleanup in this callback.
                pendingEmergencyRetry = Triple(candidate, endedInfo.remoteNumber, requireNotNull(failLine))
            } else if (isEmergency && !endedInfo.isIncoming &&
                endedInfo.connectedAtMs == 0L && !locallyEnded
            ) {
                // One dialog only: the user-facing fallback replaces the
                // generic failure chain for a never-connected emergency call.
                publishEmergencyFallback(
                    candidate,
                    telecomText.description ?: telecomText.label ?: reason,
                    null
                )
            } else {
                reportCallFailure(failureChain, failedCallTargetOf(endedInfo))
            }
        }
        // Post after this callback unwinds (engines can invoke onCallEnded on
        // a background thread), so the retry never races the cleanup below.
        fun postPendingEmergencyRetry() {
            val pending = pendingEmergencyRetry ?: return
            pendingEmergencyRetry = null
            val (candidate, number, failLine) = pending
            Handler(Looper.getMainLooper()).post {
                val retry = placeCallInternal(
                    rawNumber = number,
                    requestedLine = failLine,
                    displayName = number,
                    withVideo = false,
                    isEmergencyRetry = true
                )
                if (retry is CallPlacementResult.Blocked) {
                    publishEmergencyFallback(candidate, retry.message, labelForLine(failLine))
                }
            }
        }
        val secondaryInfo = _sipSecondaryLeg.value
        if (secondaryInfo?.callId == callKey) {
            // #59 fix-4: secondary leg ended; clear only leg2, never touch primary.
            val nowMs = System.currentTimeMillis()
            val ended = SipCallTransitions.classifyEnded(
                secondaryInfo,
                nowMs,
                endedCause,
                elapsedEndMs = SystemClock.elapsedRealtime(),
                endReason = SipEndReason.parse(reason),
                locallyEnded = locallyEnded,
                disconnectCause = cause,
                mediaLost = effectiveMediaLostEnd,
                provisionalCodes = sipProvisional[callKey]?.provisionalCodes,
                waitMs = sipWaitMs(callKey),
                localReasonText = effectiveLocalReasonText
            )
            val accountId = (secondaryInfo.lineId as? CallLineId.Sip)?.accountId.orEmpty()
            val primaryInfo = _sipActiveCall.value
            if (primaryInfo != null && primaryInfo.isConference &&
                primaryInfo.conferenceLegs.any { it.callId == callKey }
            ) {
                val updatedPrimary = SipCallTransitions.conferenceLegEnded(primaryInfo, primaryInfo.callId, callKey)
                if (updatedPrimary != null) {
                    _sipActiveCall.value = updatedPrimary
                    val hasLiveLegs = updatedPrimary.conferenceLegs.any { !it.ended }
                    val primaryLegEnded = updatedPrimary.conferenceLegs
                        .firstOrNull { it.callId == primaryInfo.callId }?.ended == true
                    if (!hasLiveLegs && primaryLegEnded) {
                        // Last live leg ended after primary was already ended; clear primary now.
                        clearSipActiveCall(primaryInfo.callId)
                    }
                }
            }
            callLogRepository.addSipCallRecord(
                remoteNumber = secondaryInfo.remoteNumber,
                remoteName = secondaryInfo.remoteName,
                accountId = accountId,
                accountLabel = secondaryInfo.lineLabel,
                direction = ended.direction,
                timestampMs = nowMs,
                durationSec = ended.durationSec,
                nameSource = secondaryInfo.nameSource,
                transcriptFuture = transcriptFuture,
                causeJson = failureSnapshotJson(ended.failureFields, ended.failureVerbatim),
                quality = takeCallQuality(callKey)
            )
            clearSipActiveCall(callKey)
            // Issue #59: if this leg was staged for a merge that now cannot
            // happen (rejected/ended before merging), resume the primary
            // that was held FOR STAGING (mergeStagedPrimaryCallId) —
            // preserve-and-resume, no redial. A manually held primary is
            // never auto-resumed. The marker is consumed either way.
            val survivingPrimary = _sipActiveCall.value
            val stagedForMerge = mergeStagedPrimaryCallId == survivingPrimary?.callId
            mergeStagedPrimaryCallId = null
            if (stagedForMerge && survivingPrimary != null && !survivingPrimary.isConference &&
                survivingPrimary.localHold == LocalHoldState.HELD
            ) {
                setSipHold(survivingPrimary.callId, false)
            }
            // #55: the ended secondary leg's alerting cleanup is scoped like
            // the primary path — ringback (cellular-idle gated) always, glyph
            // only when no other leg is still ringing.
            stopCustomRingbackIfCellularIdle()
            if (SipCallTransitions.shouldStopGlyphAfterCallEnds(
                    callKey, _sipActiveCall.value, _sipSecondaryLeg.value,
                cellularCallManager.snapshot.value.primary
                )) {
                glyphManager.stop()
            }
            // #833 item 5: secondary-leg end path publishes after the #532 flow.
            publishNoFinalResponseClass(
                callKey, secondaryInfo, reason, failureGate, locallyEnded, effectiveMediaLostEnd
            )
            // #851 Telemetry 2: the secondary leg ended normally; spend its trace.
            callLogRepository.clearSipCallTrace(callKey)
            postPendingEmergencyRetry()
            return
        }
        val info = _sipActiveCall.value
        if (info == null || info.callId != callKey) {
            clearProvisional(callKey)
            qualityStore.remove(callKey)
            // #851 Telemetry 2: an untracked end still spends any trace of this call.
            callLogRepository.clearSipCallTrace(callKey)
            postPendingEmergencyRetry()
            return
        }
        stopCustomRingbackIfCellularIdle()
        if (SipCallTransitions.shouldStopGlyphAfterCallEnds(
                callKey, _sipActiveCall.value, _sipSecondaryLeg.value,
                cellularCallManager.snapshot.value.primary
            )) {
            glyphManager.stop()
        }

        val nowMs = System.currentTimeMillis()
        val ended = SipCallTransitions.classifyEnded(
            info,
            nowMs,
            endedCause,
            elapsedEndMs = SystemClock.elapsedRealtime(),
            endReason = SipEndReason.parse(reason),
            locallyEnded = locallyEnded,
            disconnectCause = cause,
            mediaLost = effectiveMediaLostEnd,
            provisionalCodes = sipProvisional[callKey]?.provisionalCodes,
            waitMs = sipWaitMs(callKey),
            localReasonText = effectiveLocalReasonText
        )

        val accountId = (info.lineId as? CallLineId.Sip)?.accountId.orEmpty()
        if (ended.isMissed) {
            // #878: the missed notice follows the line's ring setting, so the
            // line's ring key travels with it (blank/unknown stays legacy).
            SipForegroundService.showMissedCallNotification(
                appContext,
                info.lineLabel,
                callerNumber = info.remoteNumber,
                sentName = info.remoteName.takeIf { info.nameSource == CallerNameSource.SIP_FROM },
                accountKey = accountId.takeIf { it.isNotBlank() }?.let(RingAccountKeys::sip),
                quiet = info.silencedReason(ended.direction) != null
            )
        }

        // Issue #532: 488 to a never-connected outgoing VIDEO invite ->
        // one automatic AUDIO redial (same account via normal placement,
        // so encryption policy is unchanged). Decided here from the
        // pre-cleanup snapshot; executed after clearSipActiveCall below.
        // #532 follow-up: a local cancel/hangup can still carry the final
        // response the network generated for it (487 for our CANCEL). That is
        // our end, not a peer rejection: neither surface nor redial on it
        // (locallyEnded is computed once, above, and also gates Telecom text).
        val audioRedial = !info.isConference &&
            SipCallTransitions.shouldRedialAudioAfterVideoReject(info, reason, locallyEnded)
        callLogRepository.addSipCallRecord(
            remoteNumber = info.remoteNumber,
            remoteName = info.remoteName,
            accountId = accountId,
            accountLabel = info.lineLabel,
            direction = ended.direction,
            timestampMs = nowMs,
            durationSec = ended.durationSec,
            nameSource = info.nameSource,
            transcriptFuture = transcriptFuture,
            blockReason = info.silencedReason(ended.direction),
            causeJson = failureSnapshotJson(ended.failureFields, ended.failureVerbatim),
            quality = takeCallQuality(callKey)
        )
        if (info.isConference && info.conferenceLegs.any { it.callId == callKey }) {
            val updatedPrimary = SipCallTransitions.conferenceLegEnded(info, callKey, callKey)
            val hasLiveLegs = updatedPrimary?.conferenceLegs?.any { !it.ended } == true
            if (updatedPrimary != null && hasLiveLegs) {
                _sipActiveCall.value = updatedPrimary
                // Primary leg ended but conference still has live legs; keep primary snapshot alive.
                if (SipCallTransitions.shouldResetIncomingUiShown(incomingSipUiShownForCallId, callKey)) {
                    incomingSipUiShownForCallId = null
                }
                // #833 item 5: conference-leg end path publishes before the early return.
                publishNoFinalResponseClass(
                    callKey, info, reason, failureGate, locallyEnded, effectiveMediaLostEnd
                )
                // #851 Telemetry 2: the primary leg ended although the conference lives on.
                callLogRepository.clearSipCallTrace(callKey)
                postPendingEmergencyRetry()
                return
            }
            if (updatedPrimary != null) {
                _sipActiveCall.value = updatedPrimary
            }
        }
        // #851 Telemetry 2: the call ended normally; spend its trace row.
        callLogRepository.clearSipCallTrace(callKey)
        clearSipActiveCall(callKey)
        if (audioRedial) {
            val msg = withSipReason(
                appContext.getString(R.string.sip_video_not_supported_line), endReason
            )
            // b-fix3 read-gap 4 disposition (Shri recorded, board a0f3468f;
            // pending Shri ruling, not silently absent): the #532 video->audio
            // redial is DISABLED pending Steve OK - Shri decided NO automatic
            // audio call after a refused video (488 audio redial included), so
            // this branch is dead until re-enabled. Retry button: NO Retry on
            // the first fix - "Call again" is a later step, pending Shri
            // ruling; Close only, never auto-redial.
            val failureCovers = isFailureClass(_lastCallFailure.value)
            if (!failureCovers) {
                _lastCallError.value = StrictErrorState(message = msg)
            }
            onSipLog("sip_video_488_audio_redial")
            placeCall(
                rawNumber = info.remoteNumber,
                requestedLine = CallLineId.Sip(accountId),
                displayName = info.remoteName,
                withVideo = false
            )
        } else if (SipCallTransitions.shouldSurfaceOutgoingRejection(info, reason, locallyEnded)) {
            // #532: any other final 4xx/5xx/6xx to the initial INVITE is
            // shown with its code/phrase instead of a silent generic end.
            // #833: a remote rejection surfaces only in the CallFailureDialog
            // (exact reason first, code small), never also as a call notice.
            onSipLog("sip_invite_rejected code=${endReason.code}")
        }
        // #833 item 5: primary end (incl. rejection/redial region) publishes
        // after the existing #532 flow; finals/locally-ended/media-lost are
        // suppressed inside detection, so nothing existing is reclassified.
        publishNoFinalResponseClass(
            callKey, info, reason, failureGate, locallyEnded, effectiveMediaLostEnd
        )
        postPendingEmergencyRetry()
    }

    /** #532: append the engine's SIP code/phrase to a user-facing base message. */
    private fun withSipReason(base: String, reason: SipEndReason): String =
        if (reason.display.isBlank()) base else "$base: ${reason.display}"

    override fun onSipVideoUpgradeRejected(callKey: String, reason: String) {
        // Issue #532: the audio call stays up (engine kept it); revert the
        // optimistic toggle so the UI stops claiming video, and surface why
        // the upgrade did not land instead of a silent no-op.
        // Only the newest pending upgrade attempt may be rejected: a late
        // rejection after call end or after a newer toggle is ignored here
        // (the tracker is consumed exactly once and never reinserts state).
        if (sipCallById(callKey) == null) return
        val previousLocal = videoToggles.consumeRejection(callKey) ?: return
        updateSipCallById(callKey) { current ->
            SipCallTransitions.videoUpgradeFailed(current, callKey, previousLocal, reason)
        }
        // Issue #595: no call-blocked notice here -- that state drove the
        // removed modal, which was wrong for a mid-call video upgrade on a
        // live audio call. The notice is the #532 VideoFailureBanner fed by
        // videoUpgradeFailed above (videoFailure=UPGRADE_REJECTED), which also
        // reverts the local flag to the pre-toggle capture.
        // #595 R4: log the parsed SIP code only - the engine reason text is
        // never copied into logs (it can carry a server-supplied phrase).
        // Kept out of the log expression itself: the private-diagnostics
        // guard rejects any interpolated identifier from its sensitive list.
        val sipCode = SipCallTransitions.endedSipCode(reason)
        onSipLog("sip_video_upgrade_rejected code=${sipCode ?: 0}")
    }

    override fun onRemoteHoldChanged(callKey: String, onHold: Boolean) {
        // Issue #60: a peer-initiated hold pauses the media exactly like a
        // local hold, so the active recording stops through the same path
        // (publish only on an engine-confirmed stop) before the phase leaves
        // ACTIVE. A remote resume never restarts it.
        if (onHold) stopRecordingForHold(callKey)
        // #834: remote hold/resume pauses/resumes captions on the same terms
        // as a local hold (generation boundary included).
        val pipeline = captionPipelines[callKey]
        if (onHold) pipeline?.setPaused(true)
        updateSipCallById(callKey) { current -> SipCallTransitions.remoteHold(current, callKey, onHold) }
        if (!onHold) pipeline?.setPaused(SlowPhoneCalls.paused(false, sipCallById(callKey)))
        pipeline?.setGeneration(captionGeneration.incrementAndGet())
        // After the phase: a late pause notice must see ON_HOLD, or it turns the marker on again.
        if (onHold && captionPipelines[callKey] != null) _captionsActive.value = false
    }

    override fun onCallEncryptionChanged(
        callKey: String,
        encryption: SipMediaEncryption,
        verified: Boolean,
        sasToken: String
    ) {
        updateSipCallById(callKey) { current ->
            SipCallTransitions.encryption(current, callKey, encryption, verified, sasToken)
        }
    }

    override fun onCallVideoStateChanged(
        callKey: String,
        localVideoEnabled: Boolean,
        remoteVideoEnabled: Boolean,
        incomingVideoOffer: Boolean,
        canSwitchCamera: Boolean,
        codecName: String
    ) {
        val secondary = _sipSecondaryLeg.value
        val isSecondary = secondary?.callId == callKey
        var info = if (isSecondary) secondary else _sipActiveCall.value
        if (info == null) {
            // #840: same slot-loss recovery as onCallConnected - republish from
            // the tracked connection so video state keeps reaching the UI.
            info = rebuildSipCallInfo(callKey)
        }
        info ?: return
        val resolvedCodec = codecName.takeIf { it.isNotBlank() } ?: run {
            val st = engine?.getCallStats(callKey)
            if (st != null && st.videoCodec.isNotBlank()) {
                "${st.audioCodec} / ${st.videoCodec}"
            } else {
                null
            }
        }
        // #750 Part B: a remote request on a switch-off account is never offered
        // to the user. Decline it at once: the re-INVITE must get an answer, and
        // RFC 3264 section 6 allows rejecting the offered video stream while the
        // audio stream carries on.
        val declineOffer = SipCallTransitions.shouldDeclineVideoOffer(info, incomingVideoOffer)
        // #750 Part B follow-up (B2): the offer epoch ends when the flag reports
        // false; reset early so even a skipped publish path cannot keep a stale
        // latch across epochs.
        if (!incomingVideoOffer) offerDeclineLatches.remove(callKey)
        val result = SipCallTransitions.videoState(
            current = info,
            callKey = callKey,
            local = localVideoEnabled,
            remote = remoteVideoEnabled,
            incomingOffer = incomingVideoOffer && !declineOffer,
            canSwitch = canSwitchCamera,
            codecName = resolvedCodec
        )
        val updated = result.info ?: return
        if (updated.callId != callKey) return
        if (isSecondary) {
            _sipSecondaryLeg.value = updated
        } else {
            _sipActiveCall.value = updated
            if (result.shouldUpgradeToSpeaker) {
                selectSipAudioRoute(AudioRoute.SPEAKER)
            }
            if (result.shouldNotify) {
                SipForegroundService.showOngoingCallNotification(appContext, updated)
            }
        }
        // After publishing: the engine may call back into this function at once.
        // #750 Part B follow-up (B2): one refusal per offer epoch. The engine
        // can re-report the same incoming video offer (retransmit) after the
        // auto-decline was sent; the per-call latch sends it once per epoch
        // (reset above when the offer flag reports false again).
        if (declineOffer) {
            val latch = offerDeclineLatches[callKey] ?: SipCallTransitions.OfferDeclineLatch()
            val (sendDecline, nextLatch) = latch.report(incomingVideoOffer, declineOffer)
            offerDeclineLatches[callKey] = nextLatch
            if (sendDecline) engine?.respondToRemoteVideoUpgrade(callKey, false)
        }
    }

    /**
     * Media item (b): the camera could not be used; the user's picture is not
     * being sent. Same call-identity dispatch as the other per-call events
     * (secondary leg included) and never a terminal transition.
     */
    override fun onSipCameraNotWorking(callKey: String) {
        updateSipCallById(callKey) { current ->
            SipCallTransitions.videoFailure(current, callKey, VideoFailure.CAMERA_NOT_WORKING)
        }
        onSipLog("sip_camera_not_working")
    }

    /** Media item (b): the remote video could not be displayed. */
    override fun onSipVideoDisplayError(callKey: String) {
        updateSipCallById(callKey) { current ->
            SipCallTransitions.videoFailure(current, callKey, VideoFailure.VIDEO_DISPLAY_ERROR)
        }
        onSipLog("sip_video_display_error")
    }

    override fun onSipVideoUnavailable(callKey: String, failure: VideoFailure) {
        updateSipCallById(callKey) { current ->
            SipCallTransitions.videoFailure(current, callKey, failure)
        }
        onSipLog("sip_video_unavailable reason=${failure.name}")
    }

    override fun onAudioDevicesChanged() {
        val info = _sipActiveCall.value ?: return
        val updated = SipCallTransitions.audioDevicesUpdated(
            current = info,
            audioRoute = engine?.currentRoute(info.callId) ?: info.audioRoute,
            availableRoutes = engine?.availableRoutes() ?: info.availableRoutes,
            availableCaptureRoutes = engine?.availableCaptureRoutes() ?: info.availableCaptureRoutes
        ) ?: return
        _sipActiveCall.value = updated
    }

    override fun onAudioRouteReported(
        callKey: String,
        requested: AudioRoute,
        playback: AudioRoute?,
        capture: AudioRoute?
    ) {
        // Per-call by identity: a report for an ended/replaced call is dropped
        // by the same callId check used by the other listener transitions.
        // #56 residual: route reports for the secondary leg land on the
        // secondary call, not the primary (same dispatch as other transitions).
        val isSecondary = _sipSecondaryLeg.value?.callId == callKey
        val target = if (isSecondary) _sipSecondaryLeg.value else _sipActiveCall.value
        // #1477 MARKWANTED: the engine's own headset request reaches here as
        // requested BLUETOOTH about 10 ms before Android reports the earpiece,
        // so remember it before the early return below.
        if (requested == AudioRoute.BLUETOOTH && !isSecondary &&
            _sipActiveCall.value?.callId == callKey
        ) {
            bluetoothHeadsetNoticeState = BluetoothHeadsetNoticePolicy.markBluetoothRequested(
                headsetNoticeStateFor(callKey)
            )
        }
        val updated = SipCallTransitions.audioRouteReported(
            target, callKey, requested, playback, capture
        ) ?: return
        if (isSecondary) _sipSecondaryLeg.value = updated else _sipActiveCall.value = updated
        // #831 D2: stamp the accepted report as the newest confirmation and
        // remember whether it published UNAVAILABLE (playback == null &&
        // capture == null clears both confirmed sides).
        audioRouteReportedAtElapsedMs = SystemClock.elapsedRealtime()
        lastReportUnavailable = playback == null && capture == null
        // #56 slice 5: the report was accepted and applied to call state (the
        // early return above already dropped superseded/unknown-call reports),
        // so Android's actual routes may have settled on the reported devices
        // without any AudioDeviceCallback. Re-sample them now; sample() is an
        // inactive-safe no-op that can neither register nor resurrect routes
        // after stop().
        actualRouteProvider.sample()
    }

    override fun onSipLog(line: String) {
        if (!_sipLoggingEnabled.value) return
        val stamped = "${LocalTime.now().format(timeFormatter)}  $line"
        _sipLogs.value = (_sipLogs.value + stamped).takeLast(60)
    }

    override fun onSipMessageReceived(
        accountId: String,
        fromAddress: String,
        fromName: String,
        body: String,
        messageId: String
    ) {
        val repository = voipMessageRepository ?: return
        val domain = sipAccountRepository.getAccounts().firstOrNull { it.id == accountId }?.domain.orEmpty()
        val incoming = IncomingSipText(
            accountId = accountId,
            messageId = messageId.ifBlank { UUID.randomUUID().toString() },
            remoteAddress = VoipMessageRepository.canonicalizeRemoteAddress(fromAddress, domain),
            remoteDisplayName = fromName,
            body = body,
            receivedAtMs = System.currentTimeMillis()
        )
        repository.receiveSipText(incoming) { text, kept ->
            when (kept) {
                SipTextKept.STORED -> announceIncomingMessage(text)
                // Safe on the disk but not in its thread yet.
                SipTextKept.HELD -> announceIncomingMessage(text, unsaved = true)
                // This text exists nowhere else, so the notification must say that it was not kept.
                SipTextKept.MEMORY_ONLY -> announceIncomingMessage(
                    text.copy(body = text.body + "\n" + appContext.getString(R.string.msg_not_saved)),
                    unsaved = true
                )
            }
        }
    }

    /**
     * Notification, or "read" when its thread is on screen; the same for SIP and provider messages.
     * An [unsaved] text is not in its thread, so it always gets a notification, and its own one:
     * the next text of the thread must not replace it.
     */
    fun announceIncomingMessage(saved: VoipMessage, unsaved: Boolean = false) {
        if (saved.threadKey == BLOCKED_THREAD_KEY) return
        if (!unsaved && activeMessageThreadKey == saved.threadKey) {
            voipMessageRepository?.markThreadRead(saved.threadKey)
            // #1158: clear any existing notice for the thread the user is already reading.
            SipForegroundService.cancelIncomingMessageNotification(appContext, saved.threadKey)
        } else {
            val account = sipAccountRepository.getAccount(saved.accountId)
            val lineLabel = account?.effectiveLabel ?: "SIP"
            // #878: only a real SIP account has a ring key; carrier/provider
            // rows without one keep the legacy channel.
            // #747: joined text once a "(n/m)" set completes, else the piece.
            val body = notificationBodyFor(saved).ifBlank {
                // #1114: a text-less SIP message is stored as a placeholder
                // row; the shade must say it cannot be shown, not call it
                // a picture. Blank provider rows really are pictures.
                if (saved.transport == org.evensteven.phone.model.VoipMessageTransport.SIP_SIMPLE) {
                    appContext.getString(R.string.messages_sip_cannot_show)
                } else {
                    appContext.getString(R.string.messages_mms_picture_message)
                }
            }
            val warning = (screenIncomingInternetText(appContext, saved.remoteAddress, saved.body)
                as? ScreeningOutcome.AllowWithWarn)?.listName?.let { appContext.getString(R.string.spam_warning, it) }
            SipForegroundService.showIncomingMessageNotification(
                context = appContext,
                lineLabel = lineLabel,
                senderName = saved.remoteDisplayName,
                address = saved.remoteAddress,
                sentName = saved.remoteDisplayName.takeIf { saved.transport == VoipMessageTransport.SIP_SIMPLE },
                body = body,
                warning = warning,
                threadKey = saved.threadKey,
                accountKey = account?.let { RingAccountKeys.sip(it.id) },
                tag = if (unsaved) saved.id else null
            )
        }
    }

    /** #1624: notice for an internet text that was not sent, in the words of the SIM notice. */
    fun announceUnsentMessage(message: VoipMessage, unconfirmed: Boolean, ifCurrent: (() -> Unit) -> Unit) {
        val account = sipAccountRepository.getAccount(message.accountId)
        SipForegroundService.showUnsentMessageNotification(
            context = appContext,
            lineLabel = account?.effectiveLabel ?: "SIP",
            address = message.remoteAddress,
            problem = carrierSendProblem(
                appContext,
                message.body.ifBlank { appContext.getString(R.string.messages_mms_picture_message) },
                VoipMessageSendResult.Failed("", mayHaveLeft = unconfirmed),
            ),
            threadKey = message.threadKey,
            messageId = message.id,
            accountKey = account?.let { RingAccountKeys.sip(it.id) },
            ifCurrent = ifCurrent,
        )
    }

    /**
     * Notification body for an incoming message: the joined text once the
     * counter-join set completes on this arrival, otherwise the piece body
     * with its counter (provider/token-route messages: unchanged body).
     */
    private fun notificationBodyFor(saved: VoipMessage): String {
        if (saved.transport != VoipMessageTransport.SIP_SIMPLE ||
            saved.direction != VoipMessageDirection.INCOMING
        ) {
            return saved.body
        }
        val rows = voipMessageRepository?.getMessagesForThread(saved.threadKey).orEmpty()
        return JoinNotificationPolicy.notificationBody(saved, rows)
    }

    override fun onSipMessageStateChanged(
        messageId: String,
        status: VoipMessageStatus,
        errorDetail: String
    ) {
        // #747: a piece has no row of its own; its verdict moves the whole text.
        val pieceStatus = runCatching { CjStatus.valueOf(status.name) }.getOrDefault(CjStatus.UNKNOWN)
        if (counterJoinSender.onStatus(messageId, pieceStatus, errorDetail)) return
        settleSipMessage(messageId, status, errorDetail)
    }

    /** One engine verdict for a SIP MESSAGE that has its own row. */
    private fun settleSipMessage(messageId: String, status: VoipMessageStatus, errorDetail: String) {
        val repo = voipMessageRepository ?: return
        val outcome = when (status) {
            VoipMessageStatus.SENT, VoipMessageStatus.DELIVERED ->
                SipMessageOutcomePolicy.Outcome.Accepted
            VoipMessageStatus.FAILED ->
                SipMessageOutcomePolicy.Outcome.Failed(errorDetail)
            VoipMessageStatus.REJECTED ->
                SipMessageOutcomePolicy.Outcome.Refused(errorDetail)
            VoipMessageStatus.UNKNOWN ->
                SipMessageOutcomePolicy.Outcome.NotConfirmed
            // SENDING/QUEUED/RECEIVED carry no verdict to settle.
            else -> return
        }
        // A callback can beat the row insert (engine thread vs this call);
        // the repository holds the status for the unknown id and applies it
        // on insert, so never drop it here.
        val current = repo.getMessage(repo.rowIdOf(messageId))?.status ?: VoipMessageStatus.SENDING
        val update = SipMessageOutcomePolicy.decide(current, outcome)
        if (update == null) {
            onSipLog("sip_message_status_settled status=$current")
            return
        }
        repo.settleSipSend(messageId, update.status, update.errorDetail)
    }

    /**
     * NETLOSS-5: a dispatched SIP MESSAGE can miss its terminal engine event
     * (lost final response, engine teardown, listener loss). The row must not
     * stay SENDING forever: after the confirm window it becomes UNKNOWN
     * ("Not confirmed") - never SENT, never retryable. A late engine verdict
     * still reconciles it through [SipMessageOutcomePolicy].
     */
    private fun armSipMessageDeadline(messageId: String) {
        scope.launch {
            delay(SIP_MESSAGE_CONFIRM_TIMEOUT_MS)
            val repo = voipMessageRepository ?: return@launch
            val row = repo.getMessage(messageId) ?: return@launch
            val update = SipMessageOutcomePolicy.decide(
                row.status,
                SipMessageOutcomePolicy.Outcome.NotConfirmed
            ) ?: return@launch
            onSipLog("sip_message_no_verdict status=${row.status}")
            repo.settleSipSend(messageId, update.status, update.errorDetail)
        }
    }

    private fun sipMergeDescriptor(info: UnifiedCallInfo): MergeLegDescriptor = MergeLegDescriptor(
        transport = CallTransportType.SIP,
        phase = info.phase,
        accountId = (info.lineId as? CallLineId.Sip)?.accountId,
        requiredEncryption = info.mediaEncryption,
        // Issue #59 Bug B: `canHold` requires ACTIVE+IDLE, so a primary held
        // to stage the second leg read as "not holdable" and planMerge
        // refused at merge time. The planner's holdable means "engine can
        // hold this leg and it is not mid-transition": a HELD primary is
        // exactly the staged state merge expects.
        holdable = info.engineCanHold &&
            info.localHold != LocalHoldState.PENDING_HOLD &&
            info.localHold != LocalHoldState.PENDING_RESUME &&
            info.localHold != LocalHoldState.UNCERTAIN
    )

    private fun isSecondarySipCall(callKey: String): Boolean = _sipSecondaryLeg.value?.callId == callKey

    /**
     * #1238 repair: merge staging identity rides separately from the front
     * slot order. Promotion (maybePromoteSecondary) re-points the front slot
     * at the talking leg even while a merge is staged, so the primary that
     * was held FOR staging (mergeStagedPrimaryCallId) can sit in the
     * secondary slot. Merge planning must still see the staged pair in
     * planner order (staged primary first) or the merge tile hides and
     * mergeConference refuses exactly in the #1238 state.
     */
    private fun mergeActionInStagedOrder(): MergeAction {
        val front = _sipActiveCall.value ?: return MergeAction.NONE
        val secondary = _sipSecondaryLeg.value ?: return MergeAction.NONE
        val stagedId = mergeStagedPrimaryCallId
        val slotOrder = { UnifiedCallActionPlanner.planMerge(sipMergeDescriptor(front), sipMergeDescriptor(secondary)) }
        if (stagedId == null || stagedId == front.callId) return slotOrder()
        val staged = if (secondary.callId == stagedId) {
            secondary
        } else {
            front.takeIf { it.callId == stagedId } ?: return slotOrder()
        }
        val other = if (secondary.callId == stagedId) front else secondary
        return UnifiedCallActionPlanner.planMerge(sipMergeDescriptor(staged), sipMergeDescriptor(other))
    }

    /**
     * #1238: keep the front slot holding the talking call. When the
     * secondary leg becomes ACTIVE while the front call is ON_HOLD (a
     * second call connected, or a held call resumed after a swap), swap
     * the slots so End call / Hold / Mute — which act on the front slot —
     * target the talking call, and the large display shows it. Hold and
     * resume themselves stay engine-level mid-dialog requests (RFC 3261
     * section 14); this only re-points the app's front slot at the leg
     * that is actually talking. Mirrors the promotion #1064 performs on
     * confirmed swap, extended to the dial-second-call path.
     */
    private fun maybePromoteSecondary(updatedSecondary: UnifiedCallInfo): Boolean {
        val primary = _sipActiveCall.value ?: return false
        if (primary.callId == updatedSecondary.callId) return false
        if (!SipCallTransitions.shouldPromoteSecondary(primary, updatedSecondary)) return false
        // #1064 semantics (bringSipCallToFront): the engines mute the
        // microphone for all calls, so the promoted front inherits the mute
        // the talking call must show, its captions follow it, and the audio
        // devices re-read the new front slot. A stale field would show
        // "muted" while the microphone is on (audible-when-muted).
        val promoted = updatedSecondary.copy(isMuted = primary.isMuted)
        captionPipelines[updatedSecondary.callId]?.setNearMuted(primary.isMuted)
        _sipActiveCall.value = promoted
        _sipSecondaryLeg.value = primary
        onSipLog("sip_front_promoted")
        onAudioDevicesChanged()
        SipForegroundService.showOngoingCallNotification(appContext, promoted)
        startMediaWatchdog(updatedSecondary.callId)
        return true
    }

    private fun updateSipCallById(callKey: String, transform: (UnifiedCallInfo) -> UnifiedCallInfo?): Boolean {
        val secondary = _sipSecondaryLeg.value
        if (secondary?.callId == callKey) {
            val updated = transform(secondary) ?: return false
            if (updated.callId == callKey) _sipSecondaryLeg.value = updated
            maybePromoteSecondary(updated)
            return true
        }
        val primary = _sipActiveCall.value
        if (primary?.callId == callKey) {
            val updated = transform(primary) ?: return false
            if (updated.callId == callKey) _sipActiveCall.value = updated
            // #1238 repair: a front-leg hold/remote-hold landing after the
            // secondary is already ACTIVE must re-point the front slot at the
            // talking leg (late hold-confirm race, remote peer hold).
            _sipSecondaryLeg.value?.let { maybePromoteSecondary(it) }
            return true
        }
        return false
    }

    /**
     * ES-PEI23: ScamCallCheck verdict for a ringing SIP callId. Applies only
     * while that same callId is INCOMING (wrong call, answered, ended or late
     * are discarded).
     */
    internal fun applyScamCallCheckVerdict(
        callId: String,
        verdict: org.evensteven.phone.model.ScamCallCheckVerdict,
        carry: org.evensteven.phone.model.ScamCallCheckCarry
    ): Boolean {
        if (!ScamCallCheckLookups.verifyCarry(callId, carry)) return false
        val primary = _sipActiveCall.value
        if (primary?.callId != callId || primary.phase != CallPhase.INCOMING) return false
        val updated = primary.copy(scamVerdict = verdict)
        sipScamCarries[callId] = carry
        val live = sipScamVerdictLive(updated)
        _sipActiveCall.value = live
        // If Telecom has not shown this call yet, its first post will use [live].
        SipForegroundService.refreshCallNotification(appContext, live)
        return true
    }

    /**
     * ES-PEI23 REVOCATION-FOLD snapshot re-apply recheck (SIP manager): the
     * stored verdict resurfaces on a rebuild only while it still binds this
     * call instance live - consent ENABLED fail-closed, lifetime token current,
     * resolved line and consent line still the gate's, digits still this
     * caller's canonical digits. Revoked/unclear consent, a superseding re-arm
     * or a refined line/digits clears the verdict for this call instance: zero
     * resurface, display state cleared (chip), a re-enabled line never
     * re-shows it (a new call lookups and displays once on its own).
     */
    private fun sipScamVerdictLive(info: UnifiedCallInfo): UnifiedCallInfo {
        if (info.scamVerdict == null || info.phase != CallPhase.INCOMING) return info
        val accountId = (info.lineId as? CallLineId.Sip)?.accountId
        val lineKey = if (!accountId.isNullOrBlank()) RingAccountKeys.sip(accountId) else null
        val carry = sipScamCarries[info.callId]
        val still = carry != null && ScamCallCheckLookups.reapplyVerdictStill(
            info.callId,
            carry,
            lineKey,
            SipCaller.phoneNumber(info.remoteNumber),
        )
        if (still) return info
        sipScamCarries.remove(info.callId)
        return info.copy(scamVerdict = null)
    }

    private fun clearSipActiveCall(callKey: String) {
        qualityStore.remove(callKey)
        // #1178 a call end is a state boundary: no Telecom mute re-delivery of
        // the ended call may bless a later call's artefact.
        telecomUnmuteOrigin = null
        // #754: the media watchdog only ever belongs to the primary call.
        if (mediaWatchdogKey == callKey) stopMediaWatchdog()
        // Issue #60: ending the recorded call stops its recording first.
        stopSipRecordingForCallEnd(callKey)
        // Call end/replacement drops pending without rollback: nothing left to restore.
        pendingHolds.drop(callKey)
        // #1355: a SIP leg that ends while a Telecom hold is parked for it can
        // never be applied; drop the park so it cannot stick to a dead callId.
        clearParkedTelecomHold(callKey)
        videoToggles.clear(callKey)
        crossTransportHolds.onSipCallEnded(callKey)
        // #59 fix-4: secondary leg end/hangup clears ONLY leg2; primary untouched.
        val secondary = _sipSecondaryLeg.value
        if (secondary?.callId == callKey) {
            _sipSecondaryLeg.value = null
            onSipLog("sip_merge_secondary_cleared")
            // The cleared leg may have been the emergency one holding the
            // engine silence timer off; recompute for what remains.
            engine?.let { updateEngineSilenceHangup(it) }
            // Do not touch primary call state or shared primary notification.
            if (_sipActiveCall.value == null) {
                SipForegroundService.clearCallNotification(appContext)
            }
            return
        }
        if (SipCallTransitions.shouldResetIncomingUiShown(incomingSipUiShownForCallId, callKey)) {
            incomingSipUiShownForCallId = null
        }
        val info = _sipActiveCall.value
        if (!SipCallNotificationOwnership.mayClearSharedCallNotification(info?.callId, callKey)) {
            // Stale or duplicate end for a call that is no longer current: the shared
            // ongoing-call notification and FGS ownership belong to the current call.
            return
        }
        if (info != null) {
            // Promote surviving secondary SIP leg to primary so it remains controllable.
            // #844: in one step, never through "no call": the user may be talking on
            // that leg, and a waiting SIM call would ring in full at the ear.
            // #1056/#1064: the engines mute the microphone for all calls, so the mute
            // the user sees moves along. A stale one would show "muted" while the
            // microphone is on.
            val promoted = _sipSecondaryLeg.value?.copy(isMuted = info.isMuted)
            _sipActiveCall.value = promoted
            if (promoted != null) {
                captionPipelines[promoted.callId]?.setNearMuted(promoted.isMuted)
                _sipSecondaryLeg.value = null
                SipForegroundService.showOngoingCallNotification(appContext, promoted)
                // The ended primary held the engine silence timer (and the
                // media watchdog, stopped above); recompute both for the
                // promoted leg or an ordinary survivor loses no-audio
                // protection and a connected one loses its watchdog.
                if (promoted.phase == CallPhase.ACTIVE) {
                    startMediaWatchdog(promoted.callId)
                } else {
                    engine?.let { updateEngineSilenceHangup(it) }
                }
                return
            }
            // #449: no SIP leg survives; resume a cellular leg left held by a swap.
            val cell = cellularCallManager.snapshot.value.primary
            if (UnifiedCallActionPlanner.CrossTransportSwapPolicy.resumeCellularAfterSipEnd(
                    sipEnded = true,
                    cellularPhase = cell?.phase
                )
            ) {
                cellularCallManager.toggleHold()
            }
        }
        // No SIP leg survives: restore the engine silence timer default.
        engine?.let { updateEngineSilenceHangup(it) }
        SipForegroundService.clearCallNotification(appContext)
    }

    // #834 captions: one pipeline per call, created when captions (product) or
    // the debug WAV tap is enabled and prepared at ringing (the model
    // load takes seconds - it must never start mid-speech), started on
    // connect, stopped at call end. Nothing is created on the default-off path.
    private fun ensureCaptionPipeline(callKey: String): CaptionPipeline? {
        captionPipelines[callKey]?.let { return it }
        // Captions of this call ended with a conference merge and stay ended: the
        // legs then carry other people's voices, which would be captioned
        // as the user's own. A second pipeline would also lose the transcript.
        if (captionFinalizeFutures.containsKey(callKey)) return null
        // The same for captions that are first switched on in a conference.
        if (!SlowPhoneCalls.mayStart(callKey, _sipActiveCall.value)) return null
        val debugWav = settingsRepository.isTranscriptTapEnabled()
        // Product captions decide persistence and the notification marker; the
        // debug WAV tap alone must never write a transcript or claim a marker.
        // #834 K19: this is only the value at creation - the switch can change
        // mid-call and the pipeline's own gate follows it.
        val productCaptions = settingsRepository.isCaptionsEnabled()
        val generation = captionGeneration.incrementAndGet()
        // Completed exactly once after the bounded end-of-call drain; the
        // repository then attaches the transcript to the call-history row.
        val finalized = CompletableFuture<ClosedTranscript?>()
        captionFinalizeFutures[callKey] = finalized
        slowPhoneCalls.begin(callKey)
        val pipeline = CaptionPipeline(
            callKey = callKey,
            connectElapsedMs = SystemClock.elapsedRealtime(),
            initialGeneration = generation,
            backendFactory = { backendContext -> captionBackends(backendContext.sink) },
            requested = null,
            onLiveCaptions = { live ->
                if (live.decoding) callsWithoutCaptions.onCaptions(callKey)
                val isPrimaryCall = _sipActiveCall.value?.callId == callKey
                // #834 K19: the switch is read at event time, not captured, so
                // a mid-call change applies to this pipeline immediately.
                if (isPrimaryCall && settingsRepository.isCaptionsEnabled() && captionPlans.value[callKey]?.far != false) {
                    _liveCaptions.value = live
                    // A pause notice can still arrive while the call is on hold.
                    _captionsActive.value = live.decoding &&
                        _sipActiveCall.value?.phase != CallPhase.ON_HOLD
                } else {
                    // The debug WAV tap alone never claims the product UI.
                    _liveCaptions.value = null
                }
            },
            onUnavailable = { reason ->
                // Category-only, backend-identified: never transcript text.
                when (reason) {
                    is UnavailableReason.Backend ->
                        Log.d(TAG, "captions unavailable engine=${reason.backend.name} reason=${reason.reason}")
                    UnavailableReason.AllBackends -> {
                        Log.d(TAG, "captions unavailable engine=NONE reason=all_backends")
                        callsWithoutCaptions.onNoEngine(callKey, captioningCalls())
                    }
                }
            },
            onGap = { gap -> Log.d(TAG, "captions gap direction=${gap.direction} reason=${gap.reason}") },
            // #834 caption event stream: the same store emissions the UI sees,
            // routed through the one existing event emitter (master-switch
            // gated, logcat redacted, ring serves the authenticated API feed).
            onCaptionEvent = { event -> EvenStevenEvents.caption(event) },
            nowMs = { SystemClock.elapsedRealtime() },
            debugWavSink = transcriptTap.takeIf { debugWav },
            // #834 K19: the pipeline already gates this on "captions were on
            // at some point" and emptiness (debug WAV tap alone writes no row).
            initialCaptionsOn = productCaptions,
            onFinalized = { transcript ->
                // Call end is a generation boundary: late callbacks from this
                // call are dropped by the store's key check (the store is
                // already closed here, after the drain).
                captionGeneration.incrementAndGet()
                finalized.complete(transcript)
            },
            initialPlan = CaptionPlan.of(CaptionSpeed.UNKNOWN, settingsRepository.slowPhoneCaptions()),
            onFallingBehind = { scope.launch(Dispatchers.Main) { onCaptionsFellBehind(callKey) } },
        )
        captionPipelines[callKey] = pipeline
        return pipeline
    }

    /** Main thread. */
    private fun onCaptionsFellBehind(callKey: String) {
        if (captionPipelines[callKey] == null) return
        slowPhoneCalls.onFellBehind(callKey)
        applyCaptionPlan(callKey)
    }

    private fun applyCaptionPlan(callKey: String) {
        val pipeline = captionPipelines[callKey] ?: return
        val plan = slowPhoneCalls.wanted(callKey) ?: return
        pipeline.setPlan(plan)
        if (!plan.far && _sipActiveCall.value?.callId == callKey) {
            _liveCaptions.value = null
            _captionsActive.value = false
        }
    }


    /**
     * The `:npu` speech service is the only engine (#834): empty without a
     * supported NPU, and in engine-free and F-Droid builds.
     */
    private fun captionBackends(sink: CaptionSink): List<Transcriber> =
        if (captionsSupported()) nemotronBackends(appContext, sink) else emptyList()

    /** Preloads the caption model on a background thread while the call rings. */
    private fun prepareCaptionPipeline(callKey: String) {
        if (!settingsRepository.isCaptionsEnabled() && !settingsRepository.isTranscriptTapEnabled()) return
        val pipeline = ensureCaptionPipeline(callKey) ?: return
        scope.launch(Dispatchers.Default) { pipeline.prepare() }
    }

    private fun startCaptionPipeline(callKey: String) {
        if (!settingsRepository.isCaptionsEnabled() && !settingsRepository.isTranscriptTapEnabled()) return
        val pipeline = ensureCaptionPipeline(callKey) ?: return
        // Captions switched on in a call that is already muted or on hold.
        val call = listOfNotNull(_sipActiveCall.value, _sipSecondaryLeg.value).firstOrNull { it.callId == callKey }
        // #834 K5: the pipeline was created at ringing for prepare(); the
        // caption clock origin is CONNECT, so re-anchor before the first frame.
        pipeline.reanchorConnect(SystemClock.elapsedRealtime())
        val debugWav = settingsRepository.isTranscriptTapEnabled()
        if (debugWav) transcriptTap.tapStarted(callKey)
        pipeline.start()
        if (call?.isMuted == true) pipeline.setNearMuted(true)
        if (call?.isOnHold == true) pipeline.setPaused(true)
        // #834 G: hand the pipeline to the engine that owns this call; the
        // engine adapter pulls decoded NEAR/FAR frames into the queue. A
        // default-off engine ignores this (SipEngine default no-op), so the
        // existing engines and the engineFree build are untouched.
        engine?.setPcmTapSink(callKey, pipeline)
        // The spike marker tracks the DEBUG WAV tap only, not product captions.
        _transcriptTapActive.value = debugWav
    }

    /**
     * Stops [callKey]'s pipeline (the bounded drain keeps running on its own
     * threads) and returns the future completed with the finished transcript,
     * or null when the call never had a pipeline. The call-history row is
     * written without waiting for it; the transcript is attached afterwards.
     */
    private fun stopCaptionPipeline(callKey: String): CompletableFuture<ClosedTranscript?>? {
        val pipeline = captionPipelines.remove(callKey)
        slowPhoneCalls.end(callKey)
        callsWithoutCaptions.onEnded(callKey, captioningCalls())
        if (pipeline != null) {
            // Detach the engine first so no frame arrives after the stop
            // request; the pipeline's bounded drain still runs on its own
            // drain threads. The generation bump is a call-end boundary and
            // happens in onFinalized AFTER the drain (I's design: bumping
            // before would drop the buffered audio's finals).
            engine?.setPcmTapSink(callKey, null)
            pipeline.stop()
            transcriptTap.tapStopped(callKey)
            if (captionPipelines.isEmpty()) {
                _transcriptTapActive.value = false
                _captionsActive.value = false
                _liveCaptions.value = null
            }
        }
        return captionFinalizeFutures[callKey]
    }

    // ---------------------------------------------------------------- Issue #489 debug events

    private fun debugEngineToken(): String? = _activeEngineKind.value?.name?.lowercase(Locale.US)

    /**
     * Mute CAPABILITY, not measured state: Linphone applies
     * `core.setMicEnabled`, while the production baresip port returns
     * Unsupported for setMute. Neither port has a mute getter, so this is the
     * app's request state plus what the engine can do with it.
     */
    private fun debugMicAvailable(): Boolean? = when (_activeEngineKind.value) {
        // Port identity, not a kind branch above the port: the bundled Linphone
        // port applies core.setMicEnabled while the production baresip port
        // returns Unsupported for setMute, and neither port has a mute getter,
        // so the debug stream reads the capability off the port's own bundled
        // constant until a port capability lands. null engine -> null fact.
        EngineSelection.currentKind -> true
        null -> null
        else -> false
    }

    private fun debugScreen(leg: String): String =
        if (leg == EvenStevenCallSignal.LEG_PRIMARY) DEBUG_SCREEN_PRIMARY else DEBUG_SCREEN_SECONDARY

    /** Turns one model diff into sanitized event lines; never values, only field names and enums. */
    private fun emitDebugCallSignals(leg: String, previous: UnifiedCallInfo?, current: UnifiedCallInfo?) {
        if (!EvenStevenEventStreamGate.enabled(settingsRepository.current.debugEventStreamEnabled)) {
            return
        }
        val signals = EvenStevenCallDiff.diff(leg, previous, current, micAvailable = debugMicAvailable())
        for (signal in signals) {
            when (signal) {
                is EvenStevenCallSignal.State -> {
                    // The end reason is transient: consume it exactly once when the
                    // call leaves the model, never for ordinary field updates.
                    val reason = if (signal.phase == EvenStevenCallSignal.PHASE_ENDED) {
                        previous?.callId?.let { debugEndReasons.remove(it) }
                    } else {
                        null
                    }
                    EvenStevenEvents.dispatcher.callState(
                        phase = signal.phase,
                        previousPhase = signal.previousPhase,
                        changed = signal.changed,
                        reason = reason,
                        engine = debugEngineToken(),
                        screen = debugScreen(leg),
                    )
                }

                is EvenStevenCallSignal.Route -> EvenStevenEvents.dispatcher.audioRoute(
                    requested = signal.requested,
                    playback = signal.playback,
                    capture = signal.capture,
                    screen = debugScreen(leg),
                )

                is EvenStevenCallSignal.Mic -> EvenStevenEvents.dispatcher.mic(
                    muted = signal.muted,
                    available = signal.available,
                    screen = debugScreen(leg),
                )
            }
        }
    }

    /**
     * Caches the sanitized terminal reason for the coming ENDED event. The
     * cause becomes a fixed label; the SIP code stays numeric; the engine's
     * raw text (phrase, server, exception message) never enters the stream.
     */
    private fun recordDebugEndReason(callKey: String, cause: Int, sipCode: Int?) {
        if (!EvenStevenEventStreamGate.enabled(settingsRepository.current.debugEventStreamEnabled)) return
        if (debugEndReasons.size >= DEBUG_END_REASON_CAP) debugEndReasons.clear()
        debugEndReasons[callKey] = EvenStevenEndReason.label(debugCauseLabel(cause), sipCode)
    }

    private fun debugCauseLabel(cause: Int): String = when (cause) {
        DisconnectCause.LOCAL -> "local"
        DisconnectCause.REMOTE -> "remote"
        DisconnectCause.REJECTED -> "rejected"
        DisconnectCause.BUSY -> "busy"
        DisconnectCause.CANCELED -> "canceled"
        DisconnectCause.MISSED -> "missed"
        DisconnectCause.ERROR -> "error"
        DisconnectCause.RESTRICTED -> "restricted"
        else -> "other"
    }

    private fun launchInCallActivity() {
        val result = runCatching {
            val intent = Intent(appContext, InCallActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            appContext.startActivity(intent)
        }
        if (result.isFailure) {
            Log.w(TAG, "launchInCallActivity: startActivity failed", result.exceptionOrNull())
        }
    }

    companion object {
        /** Pure form of [sipRingAccountKey] for tests: blank/null => refused marker, never "sip:". */
        fun sipRingAccountKeyPure(lineId: CallLineId?): String {
            val accountId = (lineId as? CallLineId.Sip)?.accountId
            if (!accountId.isNullOrBlank()) return RingAccountKeys.sip(accountId)
            return RingAccountKeys.SIP_UNKNOWN_REFUSED
        }

        private const val QUALITY_LOG_TICKS = 5

        /** #1249mic: sound-count window for the reopen watch (ms). */
        private const val REOPEN_SOUND_WINDOW_MS = 10_000L
        /** #1249mic: consecutive advancing uplink ticks that count as sound proven. */
        private const val REOPEN_SOUND_ADVANCE_TICKS = 2

        /** Short: this holds up ringing. */
        private const val SIP_LIST_WAIT_MS = 500L
        const val TAG = "UnifiedCallCoordinator"

        /** Raw lines under a text's error when there is no account state to quote (#864). */
        const val RAW_ACCOUNT_MISSING = "SIP_ACCOUNT_MISSING"
        const val RAW_ACCOUNT_DISABLED = "SIP_ACCOUNT_DISABLED"

        /** #844: owner-token prefix for the SIP incoming ring. */
        const val SIP_RING_OWNER_PREFIX = "sip:"

        /** #55: ended-call tombstones retained (FIFO) to block resurrection. */
        const val ENDED_SIP_CALL_KEY_CAP = 64




        /** Issue #60: refuse recording start below this free-space floor. */
        const val RECORDING_MIN_FREE_BYTES = 1_000_000L

        /** Issue #489: debug stream screens, leg-qualified (never a call id or number). */
        const val DEBUG_SCREEN_PRIMARY = "coordinator"
        const val DEBUG_SCREEN_SECONDARY = "coordinator:leg2"

        /** Issue #489: bounded end-reason cache (a conference leg may never consume its entry). */
        const val DEBUG_END_REASON_CAP = 16

        /**
         * NETLOSS-5: how long a dispatched SIP MESSAGE may stay without a
         * terminal engine verdict before its row is marked UNKNOWN. Longer
         * than the RFC 3261 non-INVITE transaction timeout (64*T1 = 32 s)
         * and the engine's 10 s transport timeout, so a real engine verdict
         * always wins the race; this only catches a lost event.
         */
        const val SIP_MESSAGE_CONFIRM_TIMEOUT_MS = 90_000L
        private const val COUNTER_JOIN_WAKE_MARGIN_MS = 5_000L
    }
}

// ES-PEI23 TOKEN-FOLD: true lifetime capture token source - monotonic global
// sequence, never reset, never reused per key - so every capture carries its
// own token and removal at call end + restart can never alias an ENDED call's
// delayed capture with a NEW same-key/line/digits call instance's capture.
private val sipSccCaptureTokenSeq = AtomicLong()

/**
 * ES-PEI23 SIP-REPAIR: fire-and-forget ScamCallCheck lookup arm for one
 * incoming SIP call, deferred OFF the engine callback thread. Consent gate
 * FIRST (the caller passes [sccConsented], resolved before anything else);
 * lookup OFF/unknown/unreadable builds no LookupBudget and resolves no
 * identityOf (zero wait, fail-closed inside start). When consented the arm
 * captures the identity inputs, enqueues the deferred capture on [executor]
 * and returns IMMEDIATELY: LookupBudget.within / result.get stay OFF the
 * engine callback thread (the capture worker resolves the identity under the
 * bounded budget off-thread; the capture future is never joined on the
 * callback/UI thread, so a delayed contacts lookup cannot hold publish/glyph/
 * ring or the callback return). The continuation gate rechecks ringing +
 * current line/digits + consent + capture token before any start, and the
 * facade fetch rechecks generation + consent + ringing + current line/digits
 * + token immediately before the GET (byte-intact facade/engine pins), so
 * answer/end/revoke during the deferred capture leave zero GET and no stale
 * verdict. A re-arm issues a NEW lifetime capture token so an older pending
 * capture is superseded (discarded before any start, zero transmission).
 */
internal fun armSipScamCheckLookup(
    callKey: String,
    number: String,
    name: String,
    sccLineKey: String?,
    sccConsented: Boolean,
    capturedLine: CallLineId?,
    capturedDigits: String?,
    capturedHome: String?,
    capturedAfterEmergency: Boolean,
    consentNow: () -> LineLookupConsent?,
    configNow: () -> ScreeningConfig,
    legActive: () -> UnifiedCallInfo?,
    legSecondary: () -> UnifiedCallInfo?,
    resolveIdentity: (String) -> CallerIdentity,
    gens: ConcurrentHashMap<String, Long>,
    executor: ExecutorService,
    /** ES-PEI23 obs3: subscribed spam-list rules naming this caller. */
    spamListRules: List<CallRule> = emptyList(),
    currentSpamListRules: () -> List<CallRule> = { spamListRules },
    /** The From host was `anonymous.invalid`; [number] is only its user part. */
    addressHidden: Boolean = false,
) {
    if (sccConsented) {
        // Deferred capture: enqueue identity resolution on the capture worker
        // off the engine callback thread; this arm returns before the
        // capture resolves (never joined here).
        // ES-PEI23 TOKEN-FOLD: true lifetime capture token per capture - the
        // monotonic global sequence never resets and is never reused per key,
        // replacing the restart-at-1 capture generation: an ENDED call's delayed
        // capture can never match a NEW same-key/line/digits call instance's
        // capture token, so removal at call end + restart can never alias.
        val captureToken = gens.compute(callKey) { _, _ -> sipSccCaptureTokenSeq.incrementAndGet() } ?: -1L
        val future = CompletableFuture.supplyAsync(
            {
                val lookups = LookupBudget()
                val sipCall = SipCaller.incomingCall(
                    address = number,
                    displayName = name,
                    identityOf = { lookups.within(CallerIdentity.LookupError) { resolveIdentity(it) } },
                    homeCountry = capturedHome,
                    afterEmergencyCall = capturedAfterEmergency,
                ).copy(spamLists = spamListRules)
                // RFC 3323 section 4.1.1.3: "the hostname value 'anonymous.invalid'
                // SHOULD be used for anonymous URIs". Such a caller asked not to be
                // identified, so the number next to it is not sent to the lookup.
                // Only here: the call screen and call screening keep what they have.
                val caller = ScamCallCheckLookups.callerOf(sipCall, sipAddress = number)
                if (addressHidden) caller.copy(presentation = CallerPresentation.WITHHELD) else caller
            },
            executor,
        )
        future.whenCompleteAsync(
            { caller, err ->
                if (err != null || caller == null) return@whenCompleteAsync
                // Continuation gate before any start: the call must still ring
                // as the published leg with the CURRENT line+digits matching
                // this callback-time capture, the CURRENT line's consent must
                // still be ENABLED, and no re-arm may have superseded this
                // capture (a re-arm issues a NEW lifetime token; the old
                // capture's token is no longer current for that key).
                val legNow = sipPublishedLegOf(callKey, legActive, legSecondary)
                val stillNow = try {
                    legNow != null && legNow.isIncoming && legNow.phase == CallPhase.INCOMING
                } catch (t: Throwable) {
                    false
                }
                val bindingStill = try {
                    legNow != null &&
                        legNow.lineId == capturedLine &&
                        SipCaller.phoneNumber(legNow.remoteNumber) == capturedDigits
                } catch (t: Throwable) {
                    false
                }
                val consentStill = try {
                    consentNow() == LineLookupConsent.ENABLED
                } catch (t: Throwable) {
                    false
                }
                // ES-PEI23 TOKEN-FOLD: completion requires token==current token
                // for that key - the lifetime capture token is never reset and
                // never reused per key, so an ENDED call's delayed capture can
                // never match the NEW same-number call instance's capture
                // (removal+restart can never alias); generation match stays
                // bound by the engine generation CAS at fetch/delivery.
                val tokenStill = gens[callKey] == captureToken
                if (!stillNow || !bindingStill || !consentStill || !tokenStill) {
                    return@whenCompleteAsync
                }
                runCatching {
                    ScamCallCheckLookups.start(
                        callKey,
                        caller,
                        configNow(),
                        lineKey = sccLineKey,
                        stillRinging = {
                            val currentSpamLists = runCatching { currentSpamListRules() }.getOrNull()
                            val leg = legActive()?.takeIf { it.callId == callKey }
                                ?: legSecondary()?.takeIf { it.callId == callKey }
                            // Published-leg gate only: pre-publish (leg == null)
                            // must not open a transmission path; the fetch
                            // rechecks this immediately before the GET and
                            // answered/ended legs fail it closed (zero GET, no
                            // stale verdict). The CURRENT line+digits re-resolved
                            // live must still match this callback-time capture,
                            // so a mid-ring refined account/number supersedes.
                            // TOKEN-FOLD fetch: token==current token for that
                            // key AND generation match (engine beforeGet
                            // generation CAS) both required before the GET.
                            leg != null && leg.isIncoming && leg.phase == CallPhase.INCOMING &&
                                leg.lineId == capturedLine &&
                                SipCaller.phoneNumber(leg.remoteNumber) == capturedDigits &&
                                currentSpamLists?.isEmpty() == true &&
                                gens[callKey] == captureToken
                        },
                        token = captureToken,
                        resolveIdentity = resolveIdentity,
                    )
                }
            },
            executor,
        )
    } else {
        // lookup OFF/unknown/unreadable: fail-closed dummy caller, no budget
        // build, no identityOf, zero wait; start() re-gates consent and keeps
        // the refinement-cancel + endCall cleanup (single gate site inside start).
        val dummy = ScamCallCheckCaller(
            number = SipCaller.phoneNumber(number),
            identity = CallerIdentity.ContactsUnavailable,
            sipAddress = number,
        )
        runCatching {
            ScamCallCheckLookups.start(
                callKey,
                dummy,
                configNow(),
                lineKey = sccLineKey,
                stillRinging = {
                    val leg = legActive()?.takeIf { it.callId == callKey }
                        ?: legSecondary()?.takeIf { it.callId == callKey }
                    leg != null && leg.isIncoming && leg.phase == CallPhase.INCOMING &&
                        leg.lineId == capturedLine &&
                        SipCaller.phoneNumber(leg.remoteNumber) == capturedDigits
                },
            )
        }
    }
}

/** The published SIP leg for [callKey] through the live leg closures, primary then secondary. */
internal fun sipPublishedLegOf(
    callKey: String,
    legActive: () -> UnifiedCallInfo?,
    legSecondary: () -> UnifiedCallInfo?,
): UnifiedCallInfo? {
    val primary = legActive()?.takeIf { it.callId == callKey }
    if (primary != null) return primary
    return legSecondary()?.takeIf { it.callId == callKey }
}
