package org.evensteven.phone.sip

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.linphone.core.Account
import org.linphone.core.AudioDevice
import org.linphone.core.AuthInfo
import org.linphone.core.Call
import org.linphone.core.CallListener
import org.linphone.core.CallListenerStub
import org.linphone.core.CallParams
import org.linphone.core.CallStats
import org.linphone.core.ChatMessage
import org.linphone.core.ChatMessageListenerStub
import org.linphone.core.ChatRoom
import org.linphone.core.Core
import org.linphone.core.CoreListenerStub
import org.linphone.core.Factory
import org.linphone.core.MediaDirection
import org.linphone.core.MediaEncryption
import org.linphone.core.PayloadType
import org.linphone.core.Reason
import org.linphone.mediastream.MediastreamerAndroidContext
import org.evensteven.feature.BundledFeatures
import org.evensteven.feature.OptionalFeature
import org.evensteven.phone.model.sanitizeCallerIdName
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioCodecBuildProfile
import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecOffering
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.VideoStreamStats
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.VideoFailure
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.lab.LabAudioConfig
import org.evensteven.phone.lab.LabAudioGate
import org.evensteven.phone.lab.LabAudioRegistry
import org.evensteven.phone.lab.LabAudioStage
import org.evensteven.phone.lab.LabAudioStep
import org.evensteven.phone.lab.LabWav
import org.evensteven.phone.lab.labAudioSteps
import org.evensteven.phone.routing.SipTarget
import org.evensteven.phone.sip.AudioDeviceKind
import org.evensteven.phone.sip.AudioOnlyProviderPolicy
import org.evensteven.phone.sip.BluetoothRetryPolicy
import org.evensteven.phone.sip.DeferredEncryptionTermination
import org.evensteven.phone.sip.EncryptionConfirmationPolicy
import org.evensteven.phone.sip.EncryptionGuard
import org.evensteven.phone.sip.IncomingAccountBinder
import org.evensteven.phone.sip.IncomingAccountSnapshot
import org.evensteven.phone.sip.MediaRelayGuard
import org.evensteven.phone.sip.RefreshTrigger
import org.evensteven.phone.sip.RelayTerminationPolicy
import org.evensteven.phone.sip.SignalingRoute
import org.evensteven.phone.sip.SipAudioDevicePolicy
import org.evensteven.phone.sip.SipDiagnostics
import org.evensteven.phone.sip.SipEngine
import org.evensteven.phone.sip.SipEngineKind
import org.evensteven.phone.sip.SocksTurnRelayPolicy
import org.evensteven.phone.sip.TransportLivenessPolicy
import org.evensteven.phone.sip.VoipEngineListener
import org.evensteven.phone.sip.droppedOrClampedFields
import org.evensteven.phone.sip.identityHostBracketedOrRaw
import org.evensteven.phone.sip.resolve
import org.evensteven.phone.sip.sendDtmfOnce
import org.evensteven.phone.sip.toSignalingRouteInput
import java.io.File
import java.util.UUID
import java.util.concurrent.Executor
import org.linphone.core.RegistrationState as LinRegState

/**
 * SIP/RTP engine built on Linphone SDK (liblinphone, GPLv3).
 * Zero GMS, zero Firebase, zero push telemetry.
 * Must be created and used on the main thread.
 */
class LinphoneEngine(
    context: Context,
    private val listener: VoipEngineListener,
    private val embeddedTailscaleRelayProvider: (SipAccount) -> Int? = { null },
    // Issue #52 Slice A: SOCKS5 signaling-only plugin loopback provider
    // (shared engine-neutral contract with BaresipSipEngine).
    private val socksRelayProvider: (SipAccount) -> Int? = { null },
    // Issue #52/#53: SOCKS5+TURN network-plugin loopback provider (shared
    // engine-neutral contract with BaresipSipEngine). Used when
    // signalingProxyType==SOCKS5 and mediaRelayPolicy==RELAY_ONLY.
    private val socksTurnRelayProvider: (SipAccount) -> Int? = { null },
    // Issue #491: relay auth token provider. When the account uses a
    // loopback relay (tailnet or SOCKS), the token rides in Contact URI
    // params; the bridge refuses first frames without it and strips it
    // before egress. Null/blank = no token param (gate stays off).
    // Null = token gate not wired (IP-only gate, legacy/test engines).
    // Wired + relay account + blank token = fail-closed refusal (#509 HOLD).
    private val relayTokenProvider: ((SipAccount) -> String?)? = null,
    private val onTransportRecovery: (SipAccount) -> Unit = {},
    private val pushContactParamsProvider: () -> String? = { null },
    // Issue #365: whether the embedded Tailscale node is RUNNING right now.
    // Default false keeps the remedy hint silent until the coordinator wires
    // it to EmbeddedTailscaleManager.status.value.isRunning.
    private val embeddedTailscaleRunningProvider: () -> Boolean = { false },
    // Issue #755 REDIRECT: instrumentation sink (shared with baresip and fed
    // at the same seams). Null = no diagnostics, no behavior change.
    private val diagnostics: SipDiagnostics? = null,
    // Issue #22 seams injected by the app through SipEngineFactoryContext:
    // the tailnet address check, the shared SIP TLS trust bundle roots and
    // the build-capability mirrors. No defaults: the provider always passes
    // the context fields.
    private val isTailscaleAddress: (String) -> Boolean,
    private val sipTrustRoots: () -> String,
    private val debugBuild: Boolean,
    private val fdroidWithoutAmr: Boolean,
    private val monOff: Boolean = false,
) : SipEngine {

    // Retained for AudioManager communication-device release (BT-SCO
    // silent-call guard in applyAudioRoute); application context only.
    private val appContext: Context = context.applicationContext

    // ABI that actually carries this APK's native libraries (split APKs:
    // nativeLibraryDir, not Build.SUPPORTED_ABIS[0], which may be a different
    // supported ABI). Used to decide whether the vendored libmsamr.so can be
    // offered (issue #1186); null only when neither is available.
    private val audioCodecAbi: String? =
        appContext.applicationInfo?.nativeLibraryDir
            ?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() }
            ?: Build.SUPPORTED_ABIS.firstOrNull()

    // #834: before the Factory, which loads the Linphone SDK (see VideoCodecOpener).
    private val videoCodecs = VideoCodecGuard(VIDEO_WIDTH, VIDEO_HEIGHT) { log(it) }
    private val factory: Factory = Factory.instance()
    private val core: Core
    private val mainHandler = Handler(Looper.getMainLooper())

    private data class SocksTurnBinding(
        val route: SignalingRoute.Spec,
        val turn: MediaRelayGuard.TurnRelaySpec,
        val loopbackPort: Int,
    )

    private val accounts = HashMap<String, Account>()
    private val accountMeta = HashMap<String, SipAccount>()
    // Issue #492: per-account evidence. `registered` survives a later failure
    // so a healthy background refresh can stay online, while `lastErrorCode`
    // blocks Refreshing until a real success clears it.
    private val registrationEvidence = HashMap<String, RegistrationEvidence>()
    private val registrationFields = HashMap<String, List<Any>>()
    private val recoveryRunnables = HashMap<String, Runnable>()
    // Issue #1372: accounts whose native object is still alive while a
    // REGISTER Expires: 0 sign-off is owed before core.removeAccount().
    // The id -> Account map lets the orphan purge skip the native object and
    // lets a re-add finalize it; the runnable map holds the bounded main-handler
    // task so shutdown can cancel/finalize it.
    private val pendingUnregisters = HashMap<String, Account>()
    private val pendingUnregisterRunnables = HashMap<String, Runnable>()
    // Issue #1372 follow-up: the deleted line's login context (liblinphone
    // AuthInfo) is retained ONLY while its sign-off REGISTER Expires: 0 can
    // still need it: a 401 challenge must be repeatable with credentials
    // (RFC 3261 22.2) before the native drop. Refs are snapshotted at delete
    // time; unrelated accounts' AuthInfo is never touched and no password or
    // credential field is ever logged. Bounded by SIGN_OFF_AUTH_EXTENSIONS_MAX.
    private val pendingSignoffAuthInfos = HashMap<String, List<AuthInfo>>()
    private val pendingSignoffAuthExtensions = HashMap<String, Int>()
    private val consecutive503Failures = HashMap<String, Int>()
    // Issue #755: transport-liveness bookkeeping. lastTraffic is a monotonic
    // (elapsedRealtime) timestamp of the last successful registration — the
    // only end-to-end liveness proof observable here, because socket writes
    // on the embedded-relay loopback leg succeed even when the remote route
    // is dead. deadReported suppresses duplicate honest-state publishes for
    // one dead episode (only an establishing Ok clears it — E1 follow-up). keepaliveRunnable
    // is the scheduled tick (main handler, like the recovery runnables).
    // #866: probeUptime is the in-flight keepalive probe, stamped on
    // SystemClock.uptimeMillis() on purpose: the timeout must measure time
    // the process could actually run and receive the answer, so CPU deep
    // sleep (which freezes uptime but not elapsedRealtime) can never age a
    // probe into a false dead verdict. Cleared by an establishing Ok or a
    // Failed callback, both of which conclude the transaction.
    private val keepaliveLastTrafficMs = HashMap<String, Long>()
    private val keepaliveDeadReported = HashSet<String>()
    private val keepaliveProbeUptimeMs = HashMap<String, Long>()
    // Issue #755 acceptance 2: explicit transport failures sticky until the
    // next establishing Ok (a failed write/transaction without a SIP answer),
    // so the liveness verdict is DEAD at any traffic recency.
    private val keepaliveExplicitFailure = HashMap<String, TransportLivenessPolicy.TransportFailure>()
    private var keepaliveRunnable: Runnable? = null
    private val socksTurnBindings = HashMap<String, SocksTurnBinding>()
    // #1314: in-dialog call update transactions this engine started (re-INVITE
    // senders: reinviteActiveRelayCalls, video downgrade/upgrade, media change).
    // key -> startedAt elapsedRealtime; settled by the next settled/terminal
    // call-state callback for the key, or auto-released past SIP Timer F (32 s)
    // so a stuck transaction can never block recovery forever.
    private val ourCallUpdates = HashMap<String, Long>()
    // #1314 settle: an open in-dialog transaction was observed since the last
    // idle signal, so the empty transition fires [onCallTransactionsIdle] once.
    private var openTransactionsSeen = false
    // #1314 settle (D): really broken = Failed ONLY. Cleared ("Unregistration
    // succeeded", liblinphone javadoc) is a clean terminal unregister - not a
    // failure - so it must never trigger the mid-call destructive teardown+
    // rebuild exception (removeAccount itself produces Cleared; counting it
    // broken would re-arm the churn under the open re-INVITE and open the gate
    // for every line) and never opens the refresh gate. Recovery for Cleared
    // stays owed outside the guard window (onAppForeground Failed||Cleared main
    // parity untouched; app_refresh's unconditional refreshRegisters covers it).
    private val reallyBrokenStates = setOf(LinRegState.Failed)
    // #1314: account ids whose rebuild syncAccounts skipped while a call update
    // was open (relay rotation only, line not really broken). Drained onto the
    // line as soon as the last open update settles, so the rotated loopback port
    // / contact params still reach liblinphone without ever tearing the line
    // down under the open re-INVITE (RFC 3261 section 14.2 500 rule). Cleared
    // when the rebuild happens by any other path.
    private val pendingRebuilds = HashSet<String>()
    // #1314 fix shape: lines dropped from the wanted set while a call runs on
    // them keep their account until the call has ended (drainRemovals).
    private val pendingRemovals = HashSet<String>()
    // #1314: true while drainPendingRebuilds rebuilds one deferred account; the
    // single-account syncAccounts call must not purge the other accounts.
    private var rebuildingDeferred = false
    // #1314 fix (2)+(3): app-owned repair-update sender state. Armed once per
    // default-network change; sends ONE repair pass when its account is
    // registered AND >= REPAIR_SETTLE_MS since the change; a pass missed because
    // an INVITE transaction was open retries when it ends. New change re-arms.
    private var repairArmed = false
    private var repairChangeMs = 0L
    private val repairCheck = Runnable { checkRepair() }
    private val repairSentKeys = HashSet<String>()
    // #1314 fix (5): set when the really-broken disarm parked the sender because
    // every waiting call's line Failed/Cleared; the line's registration Ok re-arms
    // the ONE pass exactly once, so Failed->Ok recovery without a network
    // transition still sends the owed repair pass. Cleared by any re-arm.
    private var disarmedByRecovery = false
    // #1314 fix (4): emergency call keys (placed through makeEmergencyCall) - their
    // repair update never waits behind the settle window or the retry queue.
    private val emergencyByKey = HashSet<String>()
    // #1330 marker storage (sip-net settle ask on #1330, agreed by silence): the
    // deferred-end debt keys pushed by the coordinator through noteOwedHangup;
    // exists ONCE - the contract query owesHangup reads exactly this set.
    private val owedHangupKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private val invite = OutgoingInvite<Call>()
    private val calls = HashMap<String, Call>()
    // #1314: call key -> account id, stamped at call creation so the line of a
    // live call is known even after a churn replaced the Account object.
    private val callAccountByKey = HashMap<String, String>()
    // #834: native PCM tap. The bridge exists only while the tap is enabled
    // AND the native library is packaged; per-call sinks attach when the
    // captions pipeline starts. Default off: no bridge, no name change.
    private var tapBridge: LinphoneTapBridge? = null
    // #819: the same native library also sends RTCP key-frame requests. That
    // needs no enabled tap; null when the library is not packaged.
    private val videoFeedback: PcmTapNative? by lazy {
        runCatching {
            java.util.ServiceLoader.load(PcmTapNativeFactory::class.java).firstOrNull()?.create()
        }.getOrNull()
    }
    private val tapSinks = HashMap<String, PcmTapSink>()
    // Calls whose AudioStream is running: a sink attached later binds now.
    private val tapRunningKeys = HashSet<String>()
    // One honest line per disabled episode instead of one per engine resolve.
    private var tapUnavailableLogged = false
    // Media item (b): per-call listeners for camera/display failures. The
    // core listener does not receive these; they are Call-scoped. Attached
    // when a call enters [calls] and detached at termination.
    private val callListeners = HashMap<String, CallListener>()
    // #834: keys with a running periodic video-stats log.
    private val videoStatsLogKeys = HashSet<String>()
    // Keys asked to report their next decoded frame, and those that did.
    private val videoFrameAskedKeys = HashSet<String>()
    private val videoFrameSeenKeys = HashSet<String>()
    // #819: per call, how long the decoder takes for the next picture.
    private val videoFrameProbes = HashMap<String, VideoFrameProbe>()
    // The decoder reports no picture size between a probe request and its answer.
    private val videoReceivedSizes = HashMap<String, Pair<Int, Int>>()
    // #819: last key-frame arm result per call key, so re-arming from the
    // 5 s tick does not log a line every tick on a stable arm.
    private val keyFrameArmResults = HashMap<String, Int>()
    // #819: far-end RTCP report age per stream key, observation-based.
    private val farReportAge = FarReportAgeTracker()

    // #834: calls that owe the user a reason for having no video.
    private val pendingVideoNotices = HashMap<String, VideoFailure>()
    private val offeredVideoKeys = HashSet<String>() // we accepted the peer's video
    private val invitedWithVideoKeys = HashSet<String>()
    private val videoRunningSinceMs = HashMap<String, Long>()
    // Per-call SOCKS+TURN binding pinned at call creation/incoming INVITE (#49/#52/#53)
    // so mid-call account edits cannot orphan re-INVITE or fail-closed TURN teardown.
    private val callSocksTurnBindingByKey = HashMap<String, Pair<String, SocksTurnBinding>>()
    private val requiredByKey = HashMap<String, SipMediaEncryption>()
    private val relayRequiredByKey = HashSet<String>()
    // Issue #365: accounts whose liblinphone route went through the embedded
    // tsnet relay (127.0.0.1:<port>), so a later I/O failure can tell a direct
    // account (remedy: enable the relay) from a relayed one (no remedy hint).
    private val relayedAccountIds = HashSet<String>()
    private val relayFirstNonRelayAtMsByKey = HashMap<String, Long>()
    // Issue #46/#50 settle hold: first unsettled NONE observation per key
    // (elapsedRealtime) plus its bounded re-check runnable. Cleared when
    // the pin confirms, on termination, on finishCall, and at shutdown.
    private val encryptionMismatchSinceByKey = HashMap<String, Long>()
    private val encryptionSettleRunnables = HashMap<String, Runnable>()
    // Posted deferred terminations (#46 race, PR #284 HOLD): tracked so a
    // later Forward settle cancels them via cancelEncryptionHold exactly
    // like the settle re-checks above; the holder token additionally
    // suppresses a runnable the handler already dequeued.
    private val encryptionTerminateRunnables = HashMap<String, DeferredEncryptionTermination>()
    private val earlyMediaEncryption =
        EarlyMediaEncryptionCheck { delayMs, task -> mainHandler.postDelayed(task, delayMs) }
    private val incomingPins = HashMap<String, Pair<String, SipMediaEncryption>>()
    private val connectedKeys = HashSet<String>()
    // Issue #1102: keys the peer ANSWERED (Connected/StreamsRunning
    // observed), marked independently of the encryption Forward so a
    // BYE landing inside the encryption-settle window still counts as
    // answered for the Q.850 suppression verdict. Removed at call end.
    private val q850AnsweredKeys = HashSet<String>()
    // Issue #532: keys with a sent-but-unsettled mid-call video upgrade
    // re-INVITE. The next settled StreamsRunning (or an Error) resolves it:
    // video params enabled = accepted; otherwise the upgrade was rejected
    // and the listener is told (audio call stays up per RFC 3261).
    private val pendingVideoUpgradeKeys = HashSet<String>()
    // A PBX can answer our upgrade re-INVITE with video on before the far end
    // decides, and a later decline then never reaches this side. So an upgrade
    // that asked for remote video lands only once that video really arrives.
    private val videoUpgradeWatch = LinphoneVideoUpgradeWatch()
    private val videoUpgradeWatchRunnables = HashMap<String, Runnable>()
    // #595 B side: the accepting side has already been asked; shorter grace.
    private val videoUpgradeWatchAccept = LinphoneVideoUpgradeWatch(LinphoneVideoUpgradeWatch.ACCEPT_GRACE_TICKS)
    private val videoUpgradeWatchAcceptRunnables = HashMap<String, Runnable>()
    private val videoPromptTimers = HashMap<String, Runnable>()
    // Keys whose upgrade was refused while the params may still claim video:
    // packet count at the refusal, so remote video stays off until more arrive.
    private val refusedVideoPackets = HashMap<String, Long>()
    private val remoteHeldKeys = HashSet<String>()
    // Calls the core reported locally paused; StreamsRunning only confirms a
    // resume when the call was actually paused first.
    // Issue #57/#58: asymmetric local-pause marker (see LinphoneLocalPauseMarker).
    private val localPauseMarker = LinphoneLocalPauseMarker()
    private val micReopen = LinphoneMicReopen(
        resume = ::resumeAfterMicReopen,
        later = { delayMs, task -> mainHandler.postDelayed(task, delayMs) },
        onStuck = ::showStuckMicReopenHold,
    )
    private val endedKeys = HashSet<String>()

    // #845 lab-only file audio: the one call currently fed from a WAV file
    // instead of the mic, and the timer that ends a one-shot source. The
    // SDK's file mode (Core.useFiles) is process-global, so at most one
    // lab-fed call exists at a time; everything here stays inert unless a
    // debug build AND an adb-configured SIP account are both present.
    private var labAudioKey: String? = null
    private var labAudioAccount: String? = null
    private var labAudioConfig: LabAudioConfig? = null
    private var labAudioStop: Runnable? = null
    private val labAudioResyncedKeys = HashSet<String>()

    private var lastBluetoothDeviceRefresh: Long? = null
    private var pendingBluetoothRetry: Pair<String, Runnable>? = null

    // #831: at most one pending player rebuild (see schedulePlayerRebuild).
    // playerRebuildNudge is true only while rebuildPlayerStream passes through
    // its stand-in device, so that device is never published as a route.
    // playerRebuildWindowEnd is non-null only while the SDK's route changes are off.
    private var pendingPlayerRebuild: Runnable? = null
    private var playerRebuildWindowEnd: Runnable? = null
    private var playerRebuildKey: String? = null
    private var playerRebuildNudge = false

    // #831: call whose player already left Bluetooth (movePlayerOffBluetooth), until its route is applied.
    private var playerMovedOffBluetoothKey: String? = null

    // #831: a return to Bluetooth whose player waits for the headset link
    // (see waitForBluetoothLink), and the marker for the apply that ends the wait.
    private val bluetoothLinkWait by lazy {
        BluetoothLinkWait(
            now = android.os.SystemClock::elapsedRealtime,
            startTimer = { task -> mainHandler.postDelayed(task, BluetoothAudioRoutePolicy.BLUETOOTH_LINK_TIMEOUT_MS) },
            stopTimer = mainHandler::removeCallbacks,
            isConfirmed = ::bluetoothCommDeviceActive
        )
    }
    private var bluetoothLinkWaitDone = false

    // #831: this app's own communication device choices, withdrawn at the latest
    // when the last call ends: a phone device (see selectPhoneCommDevice) or the headset.
    private var phoneCommDeviceSelected = false
    private var headsetCommDeviceSelected = false
    // #831 D1: per-call Bluetooth leave/return cycle. A return to Bluetooth
    // after a leave must re-assert Android's communication device; the SDK's
    // legacy startBluetoothSco() pair is ignored while a call owns SCO.
    private val bluetoothCycleByKey = HashMap<String, BluetoothAudioRoutePolicy.Cycle>()

    // #831 D4/#831-followup P1+P2: bounded bookkeeping for callback-driven
    // dead-comm-device re-applies. The in-flight claim is released when a
    // posted attempt finishes (P1: a finished attempt that ended with the
    // comm device still not Bluetooth must not spend every later distinct
    // callback in the episode), while the per-episode attempt count is
    // retained and caps applies at
    // BluetoothDeadCommReapplyBookkeeping.MAX_ATTEMPTS_PER_EPISODE per
    // mismatch episode, so device-changed callbacks our own applies produce
    // cannot storm setCommunicationDevice/stream restarts while SCO
    // negotiates. The budget resets only on a comm-device Bluetooth
    // observation, on leaving Bluetooth, or on call end (resetEpisode).
    private val bluetoothDeadCommReapplyBookkeeping = BluetoothDeadCommReapplyBookkeeping()

    // #831-followup P2: comm-device change seam (API 31+ only, verified in
    // the API 35 android.jar: AudioManager.addOnCommunicationDeviceChanged-
    // Listener exists since API 31). The SDK device-changed callback can
    // precede the communication-device clear landing, after which no
    // callback re-drives the dead-comm re-apply; this listener fires on the
    // clear itself. Fail-closed by construction: registered/unregistered
    // under runCatching, a no-op below API 31 or without an AudioManager,
    // and the body below only forwards to the guarded schedule seam — it
    // reads no device, name or type and plays/selects no audio itself.
    // Whether a given device/OS actually dispatches this for an SCO
    // comm-device clear is a device observation still owed (OBS in FINDINGS),
    // not claimed here; the SDK-callback path remains as the other seam.
    private val mainExecutorCompat = Executor { command -> mainHandler.post(command) }

    // Held as Any so no API-31 listener type is created (or referenced by a
    // field type) on API 30 devices where the interface does not exist:
    // the listener object is created only inside the SDK_INT-gated
    // register call below, and cast back only inside the gated unregister.
    @Volatile
    private var bluetoothCommDeviceChangedListener: Any? = null

    private fun registerBluetoothCommDeviceListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (bluetoothCommDeviceChangedListener != null) return
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val listener = AudioManager.OnCommunicationDeviceChangedListener { _device ->
            if (closedFlag || shutdownInProgress) {
                return@OnCommunicationDeviceChangedListener
            }
            runCatching {
                if (bluetoothCommDeviceActive()) bluetoothLinkWait.finish(BluetoothLinkWait.End.LINK_UP)
                core.currentCall?.let { scheduleBluetoothDeadCommReapply(it) }
            }
        }
        runCatching {
            am.addOnCommunicationDeviceChangedListener(mainExecutorCompat, listener)
            bluetoothCommDeviceChangedListener = listener
        }
    }

    private fun unregisterBluetoothCommDeviceListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val listener = bluetoothCommDeviceChangedListener
            as? AudioManager.OnCommunicationDeviceChangedListener ?: return
        bluetoothCommDeviceChangedListener = null
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            am.removeOnCommunicationDeviceChangedListener(listener)
        }
    }

    // #831 D5: debug-only capture probe. Armed for a call whose dialed user is
    // the PBX recorder extension (the one-way uplink test), run once after the
    // Bluetooth capture device is applied, and dropped with the call. The
    // gates in CaptureProbePolicy make it a no-op in release builds and on
    // every non-Bluetooth route; it logs integer energy only (no samples).
    private val captureProbeArmedKeys = HashSet<String>()
    private val captureProbeRanKeys = HashSet<String>()
    private var captureProbeExecutor: java.util.concurrent.ExecutorService? = null

    // Issue #46 terminal-close state. Set LAST in shutdown() (after the
    // listener is removed and the core stopped) so call-end callbacks
    // emitted synchronously by terminateAllCalls still flow through
    // finishCall/endedKeys exactly once. See shutdown().
    @Volatile
    private var closedFlag = false

    // Re-entrancy guard: a listener callback fired synchronously by
    // terminateAllCalls during shutdown must not start a second sequence.
    private var shutdownInProgress = false

    // #1371: SIP Call-IDs of incoming INVITEs the stack refused before the
    // app saw them as a live call (EarlyAborted/busy), already reported to the
    // coordinator. Dedupe per engine instance; retransmissions share Call-ID.
    // Bounded FIFO to avoid unbounded growth over long-lived engine sessions.
    private val reportedEarlyRefusedCallIds = object : LinkedHashSet<String>() {
        override fun add(element: String): Boolean {
            val added = super.add(element)
            while (size > EARLY_REFUSED_CALL_ID_CAP) {
                val eldest = iterator().next()
                remove(eldest)
            }
            return added
        }
    }

    private val coreListener = object : CoreListenerStub() {
        override fun onAccountRegistrationStateChanged(
            core: Core,
            account: Account,
            state: LinRegState,
            message: String
        ) {
            if (closedFlag) return
            observePendingSignoff(account, state)
            handleRegistration(account, state, message)
            // #1314 fix (5): a sender parked by the really-broken disarm re-arms
            // exactly once on registration Ok - Failed->Ok recovery owes the pass
            // even without a network transition (recovery rungs refresh without
            // one and registration Ok fires no onNetworkReachable). One-shot:
            // the debt is consumed here; the settle window still gates the send
            // and the epoch (repairChangeMs / repairSentKeys) is untouched, so
            // one-per-change holds and already-sent calls are not re-sent.
            if (!repairArmed && disarmedByRecovery && state == LinRegState.Ok) {
                disarmedByRecovery = false
                repairArmed = true
                mainHandler.removeCallbacks(repairCheck)
            }
            // #1314 fix (2): registration Ok (or any state) re-checks the armed
            // repair pass; the settle window still gates the send itself.
            mainHandler.post { checkRepair() }
        }

        override fun onNetworkReachable(core: Core, reachable: Boolean) {
            if (closedFlag) return
            // #1314 fix (2): every default-network reachability transition re-arms
            // the ONE repair pass and restarts its settle window.
            noteDefaultNetworkChange()
        }

        override fun onCallLogUpdated(core: Core, callLog: org.linphone.core.CallLog) {
            if (closedFlag) return
            handleCallLogUpdated(callLog)
        }

        override fun onCallStateChanged(
            core: Core,
            call: Call,
            state: Call.State,
            message: String
        ) {
            if (closedFlag) return
            if (state == Call.State.IncomingReceived || state == Call.State.IncomingEarlyMedia) {
                handleCallState(call, state, message)
            } else {
                invite.dispatchState(call, state.isTerminal(), ::storedKeyOf) {
                    handleCallState(call, state, message)
                }
            }
        }

        override fun onCallEncryptionChanged(
            core: Core,
            call: Call,
            mediaEncryptionEnabled: Boolean,
            authenticationToken: String?
        ) {
            if (closedFlag) return
            val key = keyOf(call)
            if (key != null) {
                emitEncryptionState(key, call, authenticationToken)
            } else if (invite.active) {
                invite.defer(call) { keyOf(call)?.let { emitEncryptionState(it, call, authenticationToken) } }
            }
        }

        override fun onAudioDevicesListUpdated(core: Core) {
            if (closedFlag) return
            listener.onAudioDevicesChanged()
        }

        override fun onAudioDeviceChanged(core: Core, audioDevice: AudioDevice) {
            if (closedFlag || shutdownInProgress) return
            if (playerRebuildNudge) return // #831: stand-in device, not a route
            listener.onAudioDevicesChanged()
            // #831 D4: the framework can move the player stream off Bluetooth
            // with no route change at all (call-start race). That event must
            // re-trigger the apply-time dead-comm-device healing — guarded
            // and posted, never a bare level-triggered re-apply in-callback.
            val call = core.currentCall ?: return
            scheduleBluetoothDeadCommReapply(call)
        }

        override fun onMessageReceived(core: Core, chatRoom: ChatRoom, message: ChatMessage) {
            if (closedFlag) return
            handleIncomingSipMessage(chatRoom, message)
        }
    }

    init {
        factory.setDebugMode(false, "EvenSteven")
        val nativeLibDir = context.applicationContext.applicationInfo?.nativeLibraryDir
        if (!nativeLibDir.isNullOrBlank()) {
            runCatching { factory.mspluginsDir = nativeLibDir }
        }
        // #1314 fix (1): the SDK's own call repair is switched off BEFORE the core
        // starts (core.start() below). SDK linphone-sdk-android 5.5.52
        // CallSessionPrivate::repairIfBroken() call-session.cpp:1324-1341 gates on
        // linphone_config_get_int(config,"sip","repair_broken_calls",1) :1330 before
        // ANY repair action, so 0 stops exactly the repair family and nothing else
        // keeps firing (setBroken() marking on network down is NOT gated - it still
        // marks; only the repair INVITE family is off). What else it stops, all
        // inside repairIfBroken() :1353-1417: cancel-first of a pending re-INVITE
        // in Updating/Pausing (RFC 6141 section 5.5) :1354-1363, the
        // reinviteToRecoverFromConnectionLoss() re-INVITE for
        // StreamsRunning/Paused/PausedByRemote :1364-1370 (the log line
        // "MediaSession [...] is going to be updated (reINVITE) in order to recover
        // from lost connectivity" media-session.cpp:4434-4445), the 503-reject plus
        // re-INVITE for UpdatedByRemote :1372-1379, cancelInvite+retry for
        // OutgoingInit/Progress :1380-1391, repairByNewInvite(Replaces) for early
        // outgoing with remote tag :1392-1406, keep-broken for incoming early
        // states :1407-1411, refreshContactAddress() :1348-1349 and every
        // broken=false reset. Triggers that would have fired it - onNetworkReachable
        // (true) call-session.cpp:1120-1121 and registration Ok for the dest account
        // :1127-1136 - now return at the gate; the cancelDone() retry path
        // :404-413 stays dead because reinviteOnCancelResponseRequested is only set
        // inside the gated switch. The app sends the ONE repair update itself
        // instead (fix (2)-(4)).
        // #1241 case-split: watcher OFF only for tunnel-only phones (monOff).
        // [sip] auto_net_state_mon is read at core creation only; setting it
        // after createCore() has no effect, so it must ride the creation config.
        // Case 1 (no tunnel line) and mixed phones keep the SDK watcher exactly
        // as main (creation config absent = default ON).
        core = if (monOff) {
            factory.createCoreWithConfig(
                factory.createConfigFromString("[sip]\nauto_net_state_mon=0\n"),
                context.applicationContext
            ).also { it.isNetworkReachable = true }
        } else {
            factory.createCore(null, null, context.applicationContext)
        }
        core.config.setInt("sip", "repair_broken_calls", 0)
        // System store + bundled Mozilla roots + supplement (+ lab CA in debug), never
        // the lab CA alone: replacing the list broke every public TLS provider.
        core.setRootCa(sipTrustRoots())
        core.verifyServerCertificates(true)
        core.verifyServerCn(true)
        core.setUserAgent("EvenSteven", "1.0")
        // #1114: take non-text MESSAGE bodies, so the user is told about them
        // (RFC 3428 section 7).
        SipIncomingMessagePolicy.ACCEPTED_CONTENT_TYPES.forEach(core::addContentTypeSupport)
        core.setIpv6Enabled(false)
        core.setMtu(TUNNEL_SAFE_MTU)
        core.setVideoCaptureEnabled(true)
        core.setVideoDisplayEnabled(true)
        core.videoActivationPolicy?.let { policy ->
            // #1451: the pinned SDK returns a const policy, and mutating it in
            // place logs two CoreExceptions ("is const! ... clone it first").
            // Clone first (the supported writable path), set the flags on the
            // clone and install that; read-back then reflects the flags.
            val writable = policy.clone()
            writable.automaticallyInitiate = false
            writable.automaticallyAccept = false
            core.videoActivationPolicy = writable
        }
        selectPreferredFrontCamera()
        core.setKeepAliveEnabled(true)
        // #843/#844: EvenSteven owns incoming-call ringing (per-account tones,
        // silent/vibrate policies). Native ringing off only skips the Android
        // platform ringtone; liblinphone's own ringtone player would still run
        // and errors with "Can't start local ringtone without a ringtone to
        // play!" because no [sound] ring file is configured. Disable that path
        // too (the [sound] disable_ringing config switch) and its vibration.
        core.setNativeRingingEnabled(false)
        core.disableCallRinging(true)
        core.setVibrationOnIncomingCallEnabled(false)
        // #1526: no delivery, read or typing notice leaves the phone. The SDK
        // sends delivery notices by default. RFC 5438 section 14.2: "It is
        // strongly RECOMMENDED that the IM Recipient obtain the user's consent
        // before sending an IMDN."
        core.imNotifPolicy?.clear() ?: log("Receipts: SDK policy missing, not switched off")
        core.setPushNotificationEnabled(false)
        core.setRegisterOnlyWhenNetworkIsUp(false)
        core.setSipTransportTimeout(10000)
        // Adaptive-rate audio-stop defect: ARC switches G.711 to 40 ms packets
        // that far ends drop (audio dies 35-130 s in, call looks healthy).
        // Fixed 20 ms packetization instead; video keeps jitter compensation.
        // See LinphoneMediaRatePolicy.
        core.isAdaptiveRateControlEnabled = LinphoneMediaRatePolicy.ENABLE_ADAPTIVE_RATE_CONTROL
        core.isVideoAdaptiveJittcompEnabled = LinphoneMediaRatePolicy.ENABLE_VIDEO_ADAPTIVE_JITTCOMP
        core.config.setBool("sip", "use_rport", true)
        core.config.setBool("sip", "guess_hostname", true)
        core.config.setBool("sip", "only_one_codec", false)
        core.config.setBool("sip", "reinvite_on_media_change", true)
        core.config.setBool("sip", "sdp_200_ack", false)
        // #1525: the SDK keeps its own copy of every text. Hold it in memory
        // only, so nothing readable stays on the phone after a delete; the app's
        // encrypted voip_messages.db is the one stored copy. ":memory:" keeps
        // the SDK's message handling as it is, unlike running it without a
        // database. Must be set before core.start(). Files from older versions
        // are removed at app start (SdkMessageCopy).
        core.config.setString("storage", "uri", ":memory:")
        core.config.setBool("rtp", "symmetric", true)
        core.config.setInt("sip", "keepalive_period", 15000)
        core.config.setInt("sip", "reg_retry_interval", 15000)
        core.config.setBool("audio", "android_disable_audio_focus_requests", false)

        core.transports?.let { transports ->
            transports.udpPort = -1
            transports.tcpPort = -2
            transports.tlsPort = -2
            core.transports = transports
        }

        // Attachments are never fetched automatically, whatever their type.
        core.maxSizeForAutoDownloadIncomingFiles = -1
        core.isAutoDownloadVoiceRecordingsEnabled = false
        core.isAutoDownloadIcalendarsEnabled = false

        core.addListener(coreListener)
        registerBluetoothCommDeviceListener()
        core.start()
        // Issue #755: scheduled keepalive/liveness ticks (SDK-native CRLF
        // keepalive above stays enabled; the tick adds the end-to-end proof
        // and the honest dead-transport verdict between registration cycles).
        scheduleKeepaliveTick()
        // #1186: enforce the build profile before advertising anything. The pinned
        // SDK 5.4.129 does not register the vendored libmsamr.so (no public
        // plugin-load/register API; mspluginsDir alone is not enough), so AMR
        // is normally absent from audioPayloadTypes and the enable block below
        // is dormant. This removal only fires if a stale/alternate registration
        // exposes AMR in a variant that must not offer it (fdroidWithoutAmr, or
        // an ABI without the vendored plugin).
        val audioProfile = audioCodecBuildProfile()
        if (AudioCodecOffering.hidesAmr(audioProfile)) {
            val withoutAmr = core.audioPayloadTypes.filterNot { AudioCodecOffering.isAmr(it.mimeType) }
            if (withoutAmr.size != core.audioPayloadTypes.size) {
                core.setAudioPayloadTypes(withoutAmr.toTypedArray())
                log("AMR removed from core payloads: fdroidWithoutAmr=${audioProfile.fdroidWithoutAmr} abi=${audioProfile.abi}")
            }
        }
        // Codecs liblinphone leaves off but providers may require (saved user preferences in
        // applyAudioCodecPreferences still override).
        runCatching {
            core.audioPayloadTypes.forEach { pt ->
                if (DefaultAudioCodecs.turnOn(pt.mimeType)) pt.enable(true)
            }
        }
        // Enable AMR-WB / AMR-NB when the msamr plugin is loaded so VoLTE/PBX
        // gateways can negotiate AMR out of the box (saved user preferences in
        // applyAudioCodecPreferences still override). DORMANT-UNTIL-LOADED with
        // the pinned SDK 5.4.129: libmsamr.so is vendored but not registered,
        // so the list is empty and this block is a no-op. It stays correct for
        // builds/SDKs that do register the plugin.
        runCatching {
            val amr = core.audioPayloadTypes.filter { AudioCodecOffering.isAmr(it.mimeType) }
            if (amr.isEmpty()) {
                log("AMR dormant: libmsamr.so not registered by the pinned SDK 5.4.129 (or omitted by the build profile); AMR/AMR-WB will not be offered")
            } else {
                amr.forEach { it.enable(true) }
            }
        }
        // G.722/GSM/iLBC are not packaged as plugins in any shipped variant.
        // If the SDK registers them (statically or via a plugin), they may be
        // present but disabled; enable them through the existing preferences
        // path. No-op when they are absent (the normal case here).
        val codecsBeforeOptional = coreAudioCodecs()
        val optionalCodecs = AudioCodecOffering.enableRegisteredButDisabled(codecsBeforeOptional)
        if (optionalCodecs != codecsBeforeOptional) {
            applyAudioCodecPreferences(optionalCodecs.map { AudioCodecPreference(it.key, it.enabled) })
        }
        val videoTypes = runCatching { core.videoPayloadTypes }.getOrDefault(emptyArray())
        // #834: only codecs this phone runs in hardware. None = audio only.
        applyVideoCodecs(videoCodecs.offer())
        log("Video codecs: ${videoCodecs.summary()}")
        val loadedCodecs = getAudioCodecs().filter { it.enabled }.joinToString(", ") { "${it.mimeType}/${it.clockRate}" }
        val loadedVideo = videoTypes.filter { it.enabled() }.joinToString(", ") { it.mimeType }
        log("Linphone core started (audio: $loadedCodecs | video: $loadedVideo)")
        val bundledFeatures = BundledFeatures.bundledFeatures(
            fdroidWithoutAmr = fdroidWithoutAmr,
        )
        if (OptionalFeature.AMR_CODEC !in bundledFeatures) {
            log("AMR omitted (fdroidWithoutAmr): fdroidWithoutAmr=${fdroidWithoutAmr} bundledFeatures=$bundledFeatures")
        }
    }

    // ---------------------------------------------------------------- Audio Codecs

    /**
     * Returns the speech audio codecs the settings may offer, in liblinphone's
     * current SDP priority order (excluding DTMF/comfort-noise utility payloads
     * such as telephone-event and CN), minus AMR when the build profile cannot
     * provide the vendored plugin (issue #1186). G.722/GSM/iLBC are included
     * when registered; see [AudioCodecOffering.enableRegisteredButDisabled].
     */
    private fun coreAudioCodecs(): List<AudioCodecInfo> =
        core.audioPayloadTypes
            .filter { !isUtilityPayload(it) }
            .map { pt ->
                AudioCodecInfo(
                    key = AudioCodecInfo.keyOf(pt.mimeType, pt.clockRate, pt.channels),
                    mimeType = pt.mimeType,
                    clockRate = pt.clockRate,
                    channels = pt.channels,
                    enabled = pt.enabled(),
                    description = pt.description.orEmpty()
                )
            }

    private fun audioCodecBuildProfile(): AudioCodecBuildProfile =
        AudioCodecBuildProfile(
            abi = audioCodecAbi,
            fdroidWithoutAmr = fdroidWithoutAmr,
        )

    /**
     * The speech codecs the settings dialog may offer: every non-utility
     * payload liblinphone registers, minus AMR when the build profile cannot
     * provide the vendored plugin (issue #1186). G.722/GSM/iLBC are kept here
     * when registered; [AudioCodecOffering.enableRegisteredButDisabled] turns
     * them on when they are present but disabled.
     */
    override fun getAudioCodecs(): List<AudioCodecInfo> =
        AudioCodecOffering.filterForBuild(coreAudioCodecs(), audioCodecBuildProfile())

    /**
     * Applies user-configured codec priority order and enabled flags to liblinphone.
     * Utility payloads (telephone-event / CN) remain untouched so DTMF always works.
     */
    override fun applyAudioCodecPreferences(preferences: List<AudioCodecPreference>) {
        if (closedFlag) {
            listener.onSipLog("evensteven: applyAudioCodecPreferences refused: engine closed")
            return
        }
        if (preferences.isEmpty()) return
        val allTypes = core.audioPayloadTypes
        if (allTypes.isEmpty()) return

        val prefMap = preferences.associateBy { it.key.uppercase() }
        val orderMap = preferences.withIndex().associate { it.value.key.uppercase() to it.index }

        val speech = mutableListOf<PayloadType>()
        val utility = mutableListOf<PayloadType>()

        for (pt in allTypes) {
            if (isUtilityPayload(pt)) {
                utility.add(pt)
            } else {
                val isMandatory = pt.mimeType.equals("PCMU", ignoreCase = true) ||
                    pt.mimeType.equals("PCMA", ignoreCase = true)
                val key = AudioCodecInfo.keyOf(pt.mimeType, pt.clockRate, pt.channels)
                if (isMandatory) {
                    pt.enable(true)
                } else {
                    prefMap[key]?.let { pref ->
                        pt.enable(pref.enabled)
                    }
                }
                speech.add(pt)
            }
        }

        val sortedSpeech = speech.sortedBy { pt ->
            val key = AudioCodecInfo.keyOf(pt.mimeType, pt.clockRate, pt.channels)
            orderMap[key] ?: Int.MAX_VALUE
        }
        // Keep at least one speech codec enabled as safety guard
        if (sortedSpeech.none { it.enabled() } && sortedSpeech.isNotEmpty()) {
            sortedSpeech.first().enable(true)
        }

        core.setAudioPayloadTypes((sortedSpeech + utility).toTypedArray())
        val activeNames = sortedSpeech.filter { it.enabled() }.joinToString(", ") {
            "${it.mimeType}/${it.clockRate}"
        }
        log("Audio codecs applied: $activeNames")
    }

    private fun isUtilityPayload(pt: PayloadType): Boolean {
        val m = pt.mimeType.lowercase()
        return m == "telephone-event" || m == "cn" || m == "red" || m == "t140"
    }

    // ---------------------------------------------------------------- SIP MESSAGE (Asterisk / VoIP SMS)

    /**
     * Sends an RFC 3428 SIP MESSAGE (SIP SIMPLE) via the requested SIP account.
     * Strictly fail-closed: requires the exact account to be loaded and registered.
     * Compatible with Asterisk res_pjsip_messaging / MessageSend() and SIP-based VoIP SMS gateways.
     * Returns the message ID if dispatched, or null on failure.
     */
    private val outgoingMessages =
        java.util.concurrent.ConcurrentHashMap<String, Pair<ChatMessage, ChatMessageListenerStub>>()
    // #1449: own outgoing texts kept briefly, so a provider-reflected copy of
    // one of them (From = this line's own identity) is recognised on arrival
    // before it can be filed as an incoming message with ourselves. Bounded;
    // field names only, never content, in logs.
    private val outgoingTextLedger =
        java.util.concurrent.ConcurrentLinkedDeque<SipSelfCopyPolicy.OutgoingRef>()
    private val outgoingLedgerRefs =
        java.util.concurrent.ConcurrentHashMap<String, SipSelfCopyPolicy.OutgoingRef>()
    private val outgoingDispatchId = java.util.concurrent.atomic.AtomicLong()

    /** #1449: forget exactly the dispatched text [ref], never an equal twin. */
    private fun dropExactLedger(ref: SipSelfCopyPolicy.OutgoingRef) {
        // Reference identity only: the dispatched entry itself leaves the
        // ledger; an equal twin (identical fields, distinct object) keeps its
        // own protection. One atomic pass removes it without draining and
        // rebuilding the deque, which could race a concurrent send's add.
        outgoingTextLedger.removeIf { it === ref }
    }

    override fun sendSipMessage(accountId: String, target: String, body: String): String? {
        val meta = accountMeta[accountId]
        val linAccount = accounts[accountId]
        if (meta == null || linAccount == null) {
            log("SIP MESSAGE blocked: account not loaded")
            return null
        }
        if (linAccount.state != LinRegState.Ok) {
            log("SIP MESSAGE blocked: account not registered (${linAccount.state.name})")
            return null
        }
        val cleanBody = body.trim()
        if (cleanBody.isEmpty()) {
            log("SIP MESSAGE blocked: empty body")
            return null
        }

        // Every refusal below logs its category (never the target/body)
        // before returning null: a silent null would leave the coordinator
        // with only its generic offline error and no engine-side trace.
        val peerUri = targetUriOf(target, meta.identityHostBracketedOrRaw())
        if (peerUri == null) {
            log("SIP MESSAGE blocked: invalid target")
            return null
        }
        val peerAddr = factory.createAddress(peerUri)
        if (peerAddr == null) {
            log("SIP MESSAGE blocked: bad peer address")
            return null
        }
        val localAddr = linAccount.params.identityAddress
        if (localAddr == null) {
            log("SIP MESSAGE blocked: no account identity")
            return null
        }

        val params = core.createDefaultChatRoomParams().apply {
            backend = ChatRoom.Backend.Basic
            isGroupEnabled = false
            isEncryptionEnabled = false
        }
        val room = core.searchChatRoom(params, localAddr, peerAddr, emptyArray())
            ?: core.createChatRoom(params, localAddr, peerAddr)
        if (room == null) {
            log("SIP MESSAGE blocked: no chat room")
            return null
        }

        val msg = room.createMessageFromUtf8(cleanBody)
        val trackedId = msg.messageId.orEmpty().ifBlank { UUID.randomUUID().toString() }
        val msgListener = object : ChatMessageListenerStub() {
            override fun onMsgStateChanged(message: ChatMessage, state: ChatMessage.State) {
                when (state) {
                    ChatMessage.State.InProgress,
                    ChatMessage.State.PendingDelivery -> {
                        listener.onSipMessageStateChanged(trackedId, VoipMessageStatus.SENDING, "")
                    }
                    // Linphone "Delivered" = SIP 200 OK for MESSAGE. For SMS
                    // gateways (voip.ms) that only proves the provider
                    // accepted the message, not endpoint delivery — show
                    // SENT honestly (overnight §1-B.6), never DELIVERED.
                    ChatMessage.State.Delivered,
                    ChatMessage.State.DeliveredToUser,
                    ChatMessage.State.Displayed -> {
                        log("SIP MESSAGE accepted by provider (SENT)")
                        listener.onSipMessageStateChanged(trackedId, VoipMessageStatus.SENT, "")
                        runCatching { message.removeListener(this) }
                        outgoingMessages.remove(trackedId)
                        outgoingLedgerRefs.remove(trackedId)
                    }
                    ChatMessage.State.NotDelivered -> {
                        val err = message.errorInfo
                        val code = err?.protocolCode ?: 0
                        val phrase = err?.phrase.orEmpty()
                        val detail = buildString {
                            if (code > 0) append("SIP $code ")
                            append(phrase)
                        }.trim()
                        log("SIP MESSAGE failed: SIP $code")
                        // The provider refused the message and said so: REJECTED with its
                        // own words, byte for byte. Without a SIP answer there is nothing
                        // provider-attributed: keep the plain FAILED outcome and never invent
                        // provider words ("Delivery failed" was an invention).
                        val status = if (code > 0) VoipMessageStatus.REJECTED else VoipMessageStatus.FAILED
                        listener.onSipMessageStateChanged(trackedId, status, detail)
                        if (code <= 0 || code == 408) {
                            // Issue #755 acceptance 2: a failed write/transaction
                            // with no SIP answer (or a 408 transaction timeout,
                            // never a provider refusal) is an explicit transport
                            // failure sticky until the next Ok — the liveness
                            // verdict turns DEAD at any recency so the account
                            // never reads Online OK for a transport known dead,
                            // and recovery re-registers promptly instead of
                            // waiting for expiry. A refused send with a real
                            // SIP answer (other code > 0) is a provider refusal:
                            // the server answered, deliberately not a transport
                            // failure (ACK-vs-registration-vs-server).
                            keepaliveExplicitFailure[accountId] =
                                if (code == 408) TransportLivenessPolicy.TransportFailure.REGISTER_TIMEOUT
                                else TransportLivenessPolicy.TransportFailure.KEEPALIVE_FAILURE
                            scheduleTransientRecovery(accountId, 0)
                        }
                        runCatching { message.removeListener(this) }
                        outgoingMessages.remove(trackedId)
                        // #1449: a refused send is never reflected back; forget exactly
                        // its ledger entry so a later arrival with the same body from
                        // another in-flight send keeps its own protection.
                        outgoingLedgerRefs.remove(trackedId)?.let(::dropExactLedger)
                    }
                    else -> Unit
                }
            }
        }
        // The SDK keeps no strong reference to our listener: without this the
        // message can be collected and its bubble shows "sending" for ever.
        outgoingMessages[trackedId] = msg to msgListener
        msg.addListener(msgListener)
        // #1449: remember the outgoing text briefly (never its peer in logs) so
        // a provider-reflected copy of it is recognised on arrival. A real
        // message to this very line is flagged toSelf so its own delivery keeps
        // arriving; the ledger stays bounded.
        val toSelf = localAddr.username == peerAddr.username &&
            localAddr.domain?.equals(peerAddr.domain, ignoreCase = true) == true
        val pushed = SipSelfCopyPolicy.OutgoingRef(
            accountId, toSelf, cleanBody, SystemClock.elapsedRealtime(), outgoingDispatchId.incrementAndGet()
        )
        outgoingTextLedger.add(pushed)
        outgoingLedgerRefs[trackedId] = pushed
        while (outgoingTextLedger.size > OUTGOING_TEXT_LEDGER_CAP) outgoingTextLedger.pollFirst()
        try {
            msg.send()
        } catch (t: Throwable) {
            // #1449: a send that blew up never reaches the provider, so it is
            // never reflected back; forget exactly this ledger entry, release
            // both tracked maps and the SDK listener, then propagate.
            dropExactLedger(pushed)
            runCatching { msg.removeListener(msgListener) }
            outgoingMessages.remove(trackedId)
            outgoingLedgerRefs.remove(trackedId)
            throw t
        }
        log("-> SIP MESSAGE sent")
        return trackedId
    }

    private fun handleIncomingSipMessage(chatRoom: ChatRoom, message: ChatMessage) {
        if (message.isOutgoing) return
        // #1114: a text-less message meant for the user (a picture or file, or
        // one empty piece of a long text) is stored as a visible placeholder
        // row, never dropped silently; only typing notices and delivery
        // reports stay invisible. The log carries type and size, never content.
        val contentType = runCatching { message.contentType }.getOrNull()
        val parts = runCatching { message.contents.toList() }.getOrDefault(emptyList())
        val partTypes = parts.mapNotNull { runCatching { "${it.type.orEmpty()}/${it.subtype.orEmpty()}" }.getOrNull() }
        val partSizes = parts.mapNotNull { runCatching { it.size }.getOrNull() }
        // Text is read from text/plain parts only (RFC 3428 section 7); every
        // other body is handled by type and never read as text.
        val text = parts.mapNotNull { part ->
            runCatching {
                if (!"text".equals(part.type, true) || !"plain".equals(part.subtype, true)) return@runCatching null
                part.utf8Text?.takeIf { it.isNotBlank() }
            }.getOrNull()
        }.joinToString("\n")
        val kind = SipIncomingMessagePolicy.classify(text, contentType, partTypes)
        when (kind) {
            SipIncomingMessagePolicy.Kind.NOT_FOR_USER -> {
                log("<- SIP MESSAGE suppressed ${SipIncomingMessagePolicy.describe(contentType, partTypes, partSizes)}")
                return
            }
            SipIncomingMessagePolicy.Kind.UNSUPPORTED_PLACEHOLDER ->
                log("<- SIP MESSAGE without text ${SipIncomingMessagePolicy.describe(contentType, partTypes, partSizes)}")
            SipIncomingMessagePolicy.Kind.TEXT -> Unit
        }

        val from = message.fromAddress ?: chatRoom.peerAddress
        val fromUser = from?.username.orEmpty()
        val fromDomain = from?.domain.orEmpty()
        val fromAddr = when {
            fromUser.isNotBlank() && fromDomain.isNotBlank() -> "$fromUser@$fromDomain"
            fromUser.isNotBlank() -> fromUser
            else -> from?.asStringUriOnly().orEmpty()
        }
        // #1489: fromAddress of a received MESSAGE can come without the display
        // name the From header carried (RFC 3261 section 20.20), so read the header.
        val sentName = from?.displayName.orEmpty().ifBlank {
            runCatching {
                message.getCustomHeader("From")?.takeIf { '<' in it }?.let {
                    Factory.instance().createAddress(it.substringBeforeLast('>') + ">")?.displayName
                }
            }.getOrNull().orEmpty()
        }
        val fromName = sentName.ifBlank { fromUser.ifBlank { fromAddr } }

        val local = message.toAddress ?: chatRoom.localAddress
        val localUser = local?.username
        val localDomain = local?.domain
        // #14: a text for a line this engine does not hold is dropped with a
        // category log line, never filed under an unrelated first account.
        // (Baresip suppresses unknown accounts the same way.)
        val accountId = linphoneMessageAccountId(accountMeta, localUser, localDomain)
        if (accountId == null) {
            log("<- SIP MESSAGE for unknown line suppressed ${SipIncomingMessagePolicy.describe(contentType, partTypes, partSizes)}")
            return
        }

        // #1449: a provider can reflect our own outgoing MESSAGE back to us
        // (From = this line's own identity, body equal to the outgoing text,
        // distinct from any IMDN). Filed as incoming it would open a separate
        // conversation with ourselves before the peer's reply. The gate fires
        // before any reply exists, correlates direction and account only —
        // never body or time alone — and keeps real messages to oneself
        // (their outgoing ref is toSelf) and ordinary peer texts (From is the
        // peer's, not ours) arriving.
        val ownIdentity = accounts[accountId]?.params?.identityAddress
        val reflectedSelfCopy = SipSelfCopyPolicy.isReflectedSelfCopy(
            ledger = outgoingTextLedger.toList(),
            accountId = accountId,
            body = text,
            fromUser = fromUser,
            fromDomain = fromDomain,
            ownUser = ownIdentity?.username,
            ownDomain = ownIdentity?.domain,
            nowMs = SystemClock.elapsedRealtime(),
        )
        if (reflectedSelfCopy) {
            log("<- SIP MESSAGE reflected self-copy suppressed ${SipIncomingMessagePolicy.describe(contentType, partTypes, partSizes)}")
            return
        }

        val nonText = kind == SipIncomingMessagePolicy.Kind.UNSUPPORTED_PLACEHOLDER &&
            SipIncomingMessagePolicy.isNonText(contentType, partTypes)
        val msgId = (if (nonText) SipIncomingMessagePolicy.NON_TEXT_ID_PREFIX else "") +
            message.messageId.orEmpty().ifBlank { UUID.randomUUID().toString() }
        log("<- SIP MESSAGE received")
        listener.onSipMessageReceived(
            accountId = accountId,
            fromAddress = fromAddr,
            fromName = fromName,
            body = text,
            messageId = msgId
        )
    }

    // ---------------------------------------------------------------- Accounts

    /**
     * #1314: any live call has an unanswered in-dialog update transaction
     * (our re-INVITE sent, a hold/resume transition, or a remote update we have
     * not answered yet). While it is open, tearing the line's registration down
     * strands the transaction: RFC 3261 section 14.1 - "a UAC MUST NOT initiate
     * a new INVITE transaction within a dialog while another INVITE transaction
     * is in progress in either direction", and the peer still holding the INVITE
     * open answers the next re-INVITE per section 14.2's 500 rule.
     * Auto-released past SIP Timer F so a stuck transaction cannot block
     * recovery forever.
     */
    private fun callUpdateOpen(): Boolean {
        val open = transactionsOpen()
        if (open) openTransactionsSeen = true
        else noteTransactionsIdle()
        return open
    }

    /** #1314 settle: any live call has an unanswered in-dialog update transaction (stale our-sent entries auto-released past SIP Timer F). */
    private fun transactionsOpen(): Boolean {
        val now = SystemClock.elapsedRealtime()
        ourCallUpdates.entries.removeAll { (_, at) -> now - at > CALL_UPDATE_OPEN_CAP_MS }
        if (ourCallUpdates.isNotEmpty()) return true
        return calls.entries.any { (_, call) ->
            val st = runCatching { call.state }.getOrNull()
            st != null && st in DIALOG_TRANSACTION_OPEN_STATES
        }
    }

    /**
     * #1314 settle: signal [VoipEngineListener.onCallTransactionsIdle] once when
     * the open-transaction set transitions non-empty -> empty (our sent update
     * settled, the call ended, or the SIP-Timer-F cap auto-released the last
     * stuck entry), so a refresh deferred while one was open runs at once.
     */
    private fun noteTransactionsIdle() {
        if (!openTransactionsSeen) return
        if (transactionsOpen()) return
        openTransactionsSeen = false
        listener.onCallTransactionsIdle()
    }

    /** #1314 settle (C): a line concluded its registration with a failure - really broken, recovery owed even mid-call. Asked ONLY for the line(s) carrying the call(s) with an open in-dialog update: a permanently failed line elsewhere (wrong password) must not open the gate for everyone, or the guard never protects the call. A line that cannot be resolved stays protected (gate closed). */
    private fun hasReallyBrokenRegistrations(): Boolean {
        val lines = openUpdateCallLineIds()
        if (lines.isEmpty()) return false
        for (id in lines) {
            val acc = accounts[id] ?: continue
            if (runCatching { acc.state }.getOrNull() in reallyBrokenStates) return true
        }
        return false
    }

    /** #1314 settle (C): account ids of the calls with an open in-dialog update transaction (our sent updates still unsettled, or a call mid Updating/Pausing/Resuming/UpdatedByRemote). */
    private fun openUpdateCallLineIds(): Set<String> {
        val lines = HashSet<String>()
        ourCallUpdates.keys.forEach { key -> accountIdOfCallKey(key)?.let { lines.add(it) } }
        calls.entries.forEach { (key, call) ->
            val st = runCatching { call.state }.getOrNull()
            if (st != null && st in DIALOG_TRANSACTION_OPEN_STATES) {
                accountIdOfCallKey(key)?.let { lines.add(it) }
            }
        }
        return lines
    }

    /** #1314: refresh gate - false only while a call update is unanswered and no line is really broken. */
    override fun refreshGate(): Boolean {
        if (!callUpdateOpen()) return true
        if (hasReallyBrokenRegistrations()) return true
        return false
    }

    // #1314 fix shape (c): calls still in setup - the dialog is not confirmed
    // yet, so no in-dialog re-INVITE may start and no registration refresh may
    // reconnect under them.
    private val CALL_SETUP_STATES = setOf(
        Call.State.IncomingReceived,
        Call.State.PushIncomingReceived,
        Call.State.OutgoingInit,
        Call.State.OutgoingProgress,
        Call.State.OutgoingRinging,
        Call.State.OutgoingEarlyMedia,
        Call.State.IncomingEarlyMedia,
    )

    /**
     * #1314 fix shape (c): relay rebound gate - false while an in-dialog call
     * update is unanswered or any live call is still in setup, unless a line
     * carrying those calls is really broken (recovery owed even mid-call, gate
     * true). Really broken lines still recover.
     */
    private fun relayReboundGate(): Boolean {
        val setupKeys = calls.entries.filter { (key, _) -> key !in endedKeys }
            .filter { (_, call) -> runCatching { call.state }.getOrNull() in CALL_SETUP_STATES }
            .map { it.key }
        if (!callUpdateOpen() && setupKeys.isEmpty()) return true
        val lines = HashSet(openUpdateCallLineIds())
        setupKeys.forEach { key -> accountIdOfCallKey(key)?.let { lines.add(it) } }
        if (lines.any { registrationReallyBroken(it) }) return true
        return false
    }

    // #1314 fix (2)+(3): the app-owned repair-update sender. Armed once per
    // default-network change (core listener onNetworkReachable); the ONE repair
    // pass goes out only when the call's account is registered AND at least
    // REPAIR_SETTLE_MS has passed since the change - counted from the change, not
    // from registration Ok, so a single network change whose Ok lands 2-3 s later
    // adds no delay. If Ok arrives before the window, the pass waits for the rest
    // and re-checks (registered? call still there? no update running?). A new
    // default-network change restarts the wait. A pass that would land while an
    // INVITE transaction is open is missed on purpose and retried when it ends.
    private fun noteDefaultNetworkChange() {
        repairChangeMs = SystemClock.elapsedRealtime()
        repairArmed = true
        disarmedByRecovery = false // fix (5): a new change owns a fresh epoch
        repairSentKeys.clear()
        mainHandler.removeCallbacks(repairCheck)
        mainHandler.post(repairCheck)
    }

    private fun checkRepair() {
        if (!repairArmed || closedFlag) return
        val now = SystemClock.elapsedRealtime()
        // #1330 spec item 5: a call that owes its hang-up (deferred offline end,
        // BYE owed until the line registers again) is skipped here - it must
        // hang up first, never repaired or resumed by this sender.
        val eligible = calls.entries
            .filter { (key, _) ->
                linphoneRepairCallEligible(key, endedKeys, repairSentKeys, ::owesHangup)
            }
            .mapNotNull { (key, call) ->
                val st = runCatching { call.state }.getOrNull() ?: return@mapNotNull null
                if (st in REPAIRABLE_CALL_STATES) key else null
            }
            .toList()
        if (eligible.isEmpty()) {
            repairArmed = false
            repairSentKeys.clear()
            return
        }
        val emergency = eligible.any { it in emergencyByKey }
        if (!emergency && now - repairChangeMs < REPAIR_SETTLE_MS) {
            // fix (2): wait for the rest of the window, then re-check.
            mainHandler.removeCallbacks(repairCheck)
            mainHandler.postDelayed(repairCheck, repairChangeMs + REPAIR_SETTLE_MS - now)
            return
        }
        val (ready, waiting) = eligible.partition { accountRegisteredForCall(it) }
        val transactionOpen = repairTransactionOpen()
        if (ready.isNotEmpty() && !transactionOpen) {
            // fix (3)+(4): one repair pass for every ready active call, held ones
            // included; encryption/hold preserved inside the update itself.
            repairSentKeys.addAll(sendRepairUpdates(ready))
        } else if (ready.isNotEmpty()) {
            // fix (3): NEVER while an INVITE transaction is open - the missed pass
            // retries when it ends (handleCallState settle re-posts checkRepair);
            // an emergency pass retries at once so it is never delayed behind it.
            mainHandler.removeCallbacks(repairCheck)
            mainHandler.postDelayed(repairCheck, if (emergency) EMERGENCY_RETRY_MS else REPAIR_RETRY_MS)
            return
        }
        // fix (2): calls whose line is still registering keep the pass armed; Ok
        // re-checks through the core listener. Really broken lines disarm (their
        // recovery is owed by the recovery paths, never by this sender).
        val waitingStuck = waiting.filter { key ->
            val id = accountIdOfCallKey(key) ?: return@filter true
            val acc = accounts[id] ?: return@filter true
            runCatching { acc.state }.getOrNull() in reallyBrokenStates
        }
        if (waiting.isNotEmpty() && waitingStuck.size == waiting.size) {
            // fix (5): really-broken recovery is owed one re-arm - the line's
            // registration Ok re-arms the sender one-shot, so Failed->Ok recovery
            // without a network transition still sends the owed repair pass. The
            // epoch bookkeeping stays (repairChangeMs / repairSentKeys untouched)
            // so the re-armed pass keeps one-per-change and never re-sends a call
            // already sent this epoch.
            disarmedByRecovery = true
            repairArmed = false
            return
        }
        val unsentReady = ready.count { it !in repairSentKeys }
        if (waiting.isEmpty() && unsentReady == 0) {
            repairArmed = false
            repairSentKeys.clear()
            return
        }
        mainHandler.removeCallbacks(repairCheck)
        mainHandler.postDelayed(repairCheck, if (unsentReady > 0 || emergency) EMERGENCY_RETRY_MS else REPAIR_RETRY_MS)
    }

    private fun accountRegisteredForCall(key: String): Boolean {
        val id = accountIdOfCallKey(key) ?: return false
        val acc = accounts[id] ?: return false
        return runCatching { acc.state }.getOrNull() == LinRegState.Ok
    }

    private fun repairTransactionOpen(): Boolean {
        if (callUpdateOpen()) return true
        return calls.entries.any { (_, call) ->
            val st = runCatching { call.state }.getOrNull()
            st != null && st in SETUP_TRANSACTION_OPEN_STATES
        }
    }

    private fun sendRepairUpdates(keys: List<String>): List<String> {
        val sent = mutableListOf<String>()
        keys.forEach { key ->
            val call = calls[key] ?: return@forEach
            runCatching {
                val params = core.createCallParams(call) ?: return@forEach
                // fix (4): keep encryption - re-pin the mandatory mode exactly like
                // the other re-INVITE senders (Issue #50); hold state is preserved
                // by the SDK state machine (Paused session -> Pausing -> sendonly,
                // media-session.cpp forceStreamsDirAccordingToState :1570-1613).
                requiredByKey[key]?.let { params.mediaEncryption = toLinphoneEncryption(it) }
                val rc = call.update(params)
                if (rc == 0) {
                    markOurCallUpdate(key)
                    sent.add(key)
                }
                log(if (rc == 0) "Network-recovery repair update sent" else "Repair update send failed rc=$rc")
            }.onFailure { err -> log("Repair update error: ${err.javaClass.simpleName}") }
        }
        return sent
    }

    private fun registrationReallyBroken(id: String): Boolean {
        val acc = accounts[id] ?: return false
        return runCatching { acc.state }.getOrNull() in reallyBrokenStates
    }

    private fun markOurCallUpdate(key: String) {
        if (key.isNotBlank()) {
            ourCallUpdates[key] = SystemClock.elapsedRealtime()
            openTransactionsSeen = true
        }
    }

    private fun settleOurCallUpdate(key: String) {
        ourCallUpdates.remove(key)
        noteTransactionsIdle()
    }

    /** #1314: the account id a call key is bound to (stamped at creation, else incoming pin / INVITE account). */
    private fun accountIdOfCallKey(key: String): String? {
        callAccountByKey[key]?.let { return it }
        incomingPins[key]?.let { (id, _) -> return id }
        val call = calls[key] ?: return null
        return runCatching { call.params?.account }?.getOrNull()?.let { accountIdOf(it) }
    }

    /** #1314: true while any live call (not ended) is bound to [id] - the line has a call running. */
    private fun lineHasLiveCall(id: String): Boolean =
        calls.entries.any { (key, _) -> key !in endedKeys && accountIdOfCallKey(key) == id }

    /**
     * #1314: apply rebuilds that syncAccounts deferred while a call update was
     * open. Runs only once no live call has an unanswered in-dialog update
     * (auto-release past SIP Timer F bounds a stuck transaction), and only for
     * accounts the engine still holds; a line disabled or refused in between
     * keeps its teardown and drops the deferral. Re-runs the account gate so
     * the rebuild carries fresh relay port / contact params, not the stale
     * snapshot taken at defer time.
     */
    private fun drainPendingRebuilds() {
        if (pendingRebuilds.isEmpty()) return
        // #1314: never re-apply while any pending line still has a live call
        // (the deferral lasts exactly until its calls ended) or while any
        // in-dialog call update is unanswered anywhere.
        if (callUpdateOpen() || pendingRebuilds.any { lineHasLiveCall(it) }) return
        val ids = pendingRebuilds.toList()
        pendingRebuilds.clear()
        ids.forEach { id ->
            val acc = accountMeta[id]?.takeIf { it.enabled } ?: return@forEach
            rebuildDeferredAccount(acc)
        }
    }

    /**
     * #1314 fix shape: apply removals that syncAccounts postponed while a live
     * call ran on the line (dropped from wanted / refused teardown rides
     * drainPendingRebuilds). Runs only once the line's calls have ended; a
     * re-added line cancels its postponement in syncAccounts.
     */
    private fun drainRemovals() {
        if (pendingRemovals.isEmpty()) return
        // #1314 fix shape: only lines whose own calls have ended drain; a line
        // still carrying a live call keeps its account until that call ended.
        val stillLive = pendingRemovals.filter { lineHasLiveCall(it) }.toSet()
        if (stillLive.size == pendingRemovals.size) return
        val ids = pendingRemovals.filter { it !in stillLive }.toList()
        pendingRemovals.clear()
        pendingRemovals.addAll(stillLive)
        ids.forEach { id ->
            if (!accounts.containsKey(id)) return@forEach
            removeAccount(id)
        }
    }

    /**
     * #1314: rebuild ONE deferred account in place - the Admitted/Refused
     * rebuild for [acc] and nothing else. Must never re-run syncAccounts with a
     * single-account list: syncAccounts purges (accounts.keys - wanted.keys),
     * so a single-account list would tear down EVERY other account while
     * rebuilding this one (two pending lines: the second loses accountMeta
     * permanently). The purge, the orphan purge and the defaultAccount churn
     * are suppressed; other lines are untouched.
     */
    private fun rebuildDeferredAccount(acc: SipAccount) {
        val prev = rebuildingDeferred
        rebuildingDeferred = true
        try {
            syncAccounts(listOf(acc))
        } finally {
            rebuildingDeferred = prev
        }
    }

    override fun syncAccounts(list: List<SipAccount>) {
        // #46 residual: a terminally closed instance refuses work (the
        // coordinator may retain this zombie as current when shutdown's
        // stop() failed; ops must not act on the stopped core).
        if (closedFlag) return
        if (!rebuildingDeferred) drainPendingRebuilds()
        val wanted = list.filter { it.enabled }.associateBy { it.id }
        if (!rebuildingDeferred) {
            // #1314: a line re-added to the wanted set cancels its postponed removal.
            pendingRemovals.removeAll(wanted.keys)
        }

        // #1314: drain's single-account rebuild re-enters here; it must rebuild
        // one account in place WITHOUT the purge, which would tear down every
        // other account (accounts.keys - wanted.keys) while rebuilding one.
        if (!rebuildingDeferred) {
            drainRemovals()
            val orphaned = (accounts.keys - wanted.keys).toList()
            // #1314 fix shape: while a call is live the orphan purge must not
            // tear down other lines' accounts mid-call - a line dropped from
            // the wanted set while a call runs on it is postponed until its
            // call has ended (drainRemovals); live-call lines survive, other
            // orphans keep the teardown.
            val orphanedLive = orphaned.filter { lineHasLiveCall(it) }
            orphanedLive.forEach { id ->
                pendingRemovals.add(id)
                log("SIP line removal postponed until its call ended (#1314)")
            }
            (orphaned - orphanedLive).forEach { removeAccount(it) }
        }

        wanted.values.forEach { acc ->
            // Descriptor gate first: a refused or IPv6-literal route never
            // reaches the relay provider or liblinphone. Field names only in
            // logs; stored host values never logged. The pure decision lives
            // in LinphoneAccountGate (identical semantics); this engine only
            // performs its side effects from the verdict.
            val route = SignalingRoute.resolve(acc.toSignalingRouteInput())
            val verdict = linphoneAccountGate(
                acc = acc,
                route = route,
                admission = {
                    val spec = route as SignalingRoute.Spec
                    SocksTurnRelayPolicy.admit(
                        account = acc,
                        route = spec,
                        nativeTurnRelayCapable = false,
                        socksRelayProvider = socksRelayProvider,
                        socksTurnRelayProvider = socksTurnRelayProvider,
                    )
                },
                pushContactParamsProvider = pushContactParamsProvider,
                embeddedTailscaleRelayProvider = embeddedTailscaleRelayProvider,
                relayTokenProvider = relayTokenProvider,
                isTailscaleAddress = isTailscaleAddress,
            )
            when (verdict) {
                is LinphoneAccountGate.Refused -> {
                    if (churnDeferredWhileCallRunning(
                            accounts.containsKey(acc.id),
                            lineHasLiveCall(acc.id),
                            registrationReallyBroken(acc.id)
                        )
                    ) {
                        // #1314 fix shape: syncAccounts Refused removeAccount(acc.id)
                        // while a call runs goes AFTER the call - the refused
                        // (disabled/deleted) line's teardown is postponed until
                        // its call has ended (drainRemovals) and it never
                        // registers again while refused; really broken lines
                        // (Failed) still tear down mid-call, recovery owed. The
                        // refusal verdict still publishes now.
                        pendingRemovals.add(acc.id)
                        listener.onRegistrationChanged(
                            AccountStatus(acc.id, verdict.state, verdict.detail)
                        )
                        verdict.log?.let { log(it) }
                        return@forEach
                    }
                    removeAccount(acc.id)
                    listener.onRegistrationChanged(
                        AccountStatus(acc.id, verdict.state, verdict.detail)
                    )
                    verdict.log?.let { log(it) }
                    return@forEach
                }
                is LinphoneAccountGate.Admitted -> {
                    val socksTurnBinding = if (verdict.viaSocksTurn) {
                        SocksTurnBinding(
                            route = verdict.socksTurnRoute!!,
                            turn = verdict.socksTurnTurn!!,
                            loopbackPort = verdict.socksTurnLoopbackPort!!,
                        )
                    } else {
                        null
                    }
                    if (registrationFields[acc.id] == verdict.registrationFields &&
                        accounts.containsKey(acc.id)
                    ) {
                        // The Video switch is not a registration field: refresh
                        // the stored account without a new REGISTER.
                        accountMeta[acc.id] = verdict.effectiveAccount
                        return@forEach
                    }
                    // #1314 (planner-mandatory shape, defer): with a call running
                    // on this line, do NOT remove/re-add the account, whatever
                    // the registration-fields diff is (relay port / xev token
                    // rotation from recovery, push-token rotation, a settings
                    // edit). removeAccount unregisters + core.removeAccount while
                    // an in-dialog call update (re-INVITE) is unanswered strands
                    // the transaction - RFC 3261 section 14.2 UAS Behavior:
                    // "A UAS that receives a second INVITE before it sends the
                    // final response to a first INVITE with a lower CSeq sequence
                    // number on the same dialog MUST return a 500 (Server
                    // Internal Error) response to the second INVITE and MUST
                    // include a Retry-After header field with a randomly chosen
                    // value of between 0 and 10 seconds." - and RFC 3261 section
                    // 15 Terminating a Session: "However, the callee's UA MUST
                    // NOT send a BYE on a confirmed dialog until it has received
                    // an ACK for its 2xx response or until the server
                    // transaction times out." - so the missed hang-up follows. Postpone the rebuild until
                    // the call has ended (drainPendingRebuilds re-runs it with
                    // fresh relay port / contact params); Really broken lines
                    // (Failed) still recover - the exception below lets their
                    // teardown+rebuild run mid-call (settle D: Cleared is a clean
                    // unregister, postponed like a healthy line).
                    if (churnDeferredWhileCallRunning(
                            accounts.containsKey(acc.id),
                            lineHasLiveCall(acc.id),
                            registrationReallyBroken(acc.id)
                        )
                    ) {
                        // #1313 coexistence: keep the account pins fresh while the
                        // rebuild is deferred (videoEnabled pin stays current).
                        accountMeta[acc.id] = verdict.effectiveAccount
                        pendingRebuilds.add(acc.id)
                        log("Call running - deferring account rebuild (#1314)")
                        return@forEach
                    }
                    pendingRebuilds.remove(acc.id)
                    removeAccount(acc.id)
                    // Issue #1372: finalize any deferred sign-off for this id
                    // before the replacement account is installed, so no old
                    // native Account outlives the swap.
                    finalizePendingUnregister(acc.id)
                    addAccount(
                        acc = verdict.effectiveAccount,
                        fields = verdict.registrationFields,
                        embeddedRelayPort = verdict.relayPort,
                        contactUriParams = verdict.contactParams,
                        routeSpec = verdict.routeSpec,
                        viaSocks = verdict.routeSpec.proxy != null,
                        socksTurnBinding = socksTurnBinding,
                    )
                }
            }
        }

        // #1314: drain's single-account rebuild stops here - the orphan purge
        // and the defaultAccount churn belong to a full syncAccounts(list) with
        // the whole enabled set; running them for one account would churn
        // core.defaultAccount away from the other lines.
        if (rebuildingDeferred) return

        // Purge any orphaned accounts in liblinphone Core (e.g. after editing username/domain)
        val liveSet = accounts.values.toList()
        core.accountList.forEach { coreAcc ->
            // Issue #1372: an account whose native object is still owed a
            // sign-off is not orphaned yet; skipping keeps the bounded window.
            if (pendingUnregisters.values.any { it === coreAcc }) return@forEach
            if (liveSet.none { it === coreAcc }) {
                runCatching {
                    val p = coreAcc.params.clone()
                    p.isRegisterEnabled = false
                    coreAcc.params = p
                }
                runCatching { core.removeAccount(coreAcc) }
            }
        }

        val firstAcc = wanted.values.firstOrNull()?.let { accounts[it.id] }
        runCatching { core.defaultAccount = firstAcc }
    }

    override fun refreshRegistrations() {
        if (closedFlag) return // #46 residual: closed-guard, see syncAccounts.
        log("Refreshing SIP registrations")
        accounts.keys.forEach { diagnostics?.refreshRequested(it, RefreshTrigger.APP_REFRESH) }
        if (core.isInBackground) {
            runCatching { core.enterForeground() }
        }
        if (!core.isNetworkReachable) {
            runCatching { core.isNetworkReachable = true }
        }
        core.refreshRegisters()
    }

    override fun onDnsServers(dns: List<String>) {
        if (closedFlag) return
        if (!monOff) return // case 1 / mixed: SDK watcher maintains DNS
        // #1241: empty list keeps the previous set (guard); never clear DNS on
        // a transient empty LinkProperties.
        if (dns.isEmpty()) return
        runCatching { core.setDnsServersApp(dns.toTypedArray()) }
    }



    /**
     * Called when the app returns to foreground. Wakes liblinphone out of background throttle
     * and recovers any accounts stuck in 503/Failed state without tearing down healthy ones.
     */
    override fun onAppForeground() {
        if (closedFlag) return // #46 residual: closed-guard, see syncAccounts.
        accounts.keys.forEach { diagnostics?.refreshRequested(it, RefreshTrigger.FOREGROUND) }
        if (core.isInBackground) {
            runCatching { core.enterForeground() }
        }
        if (!core.isNetworkReachable) {
            runCatching { core.isNetworkReachable = true }
        }
        val failedIds = accounts.entries
            .filter { (_, acc) -> acc.state == LinRegState.Failed || acc.state == LinRegState.Cleared }
            .map { it.key }
        if (failedIds.isNotEmpty()) {
            log("App resumed — recovering ${failedIds.size} failed SIP account(s)")
            failedIds.forEach { id ->
                consecutive503Failures.remove(id)
                cancelRecovery(id)
                accountMeta[id]?.let { meta ->
                    if (meta.useEmbeddedTailscale || isTailscaleAddress(meta.domain) || id in socksTurnBindings) {
                        onTransportRecovery(meta)
                    }
                }
            }
            core.refreshRegisters()
        }
    }

    override fun onNetworkAvailable() {
        if (closedFlag) return // #46 residual: closed-guard, see syncAccounts.
        if (accounts.isEmpty()) return
        accounts.keys.forEach { diagnostics?.refreshRequested(it, RefreshTrigger.NETWORK_CHANGE) }
        if (core.isInBackground) {
            runCatching { core.enterForeground() }
        }
        runCatching { core.isNetworkReachable = true }
        // #1314: while an in-dialog call update is unanswered, a line that is
        // still trying (Progress/Refreshing - the first trigger's REGISTER in
        // flight, or the remove/re-add blip's fresh account) or momentarily
        // None must not be treated as broken: re-running transport recovery
        // closes the connection the re-INVITE waits on (RFC 3261 section 14.2).
        // Really broken lines (Failed, settle D) still recover mid-call; Cleared is
        // a clean unregister and is excluded like the still-trying states.
        val updateOpen = callUpdateOpen()
        val needRecovery = accounts.entries
            .filter { (_, acc) ->
                val st = runCatching { acc.state }.getOrNull()
                recoveryEligibleWhileUpdateOpen(st?.toRegState(), updateOpen)
            }
            .map { it.key }
        if (needRecovery.isNotEmpty()) {
            log("Network available — refreshing ${needRecovery.size} SIP account(s)")
            needRecovery.forEach { id ->
                consecutive503Failures.remove(id)
                cancelRecovery(id)
                accountMeta[id]?.let { meta ->
                    if (meta.useEmbeddedTailscale || isTailscaleAddress(meta.domain) || id in socksTurnBindings) {
                        onTransportRecovery(meta)
                    }
                }
            }
            core.refreshRegisters()
        }
    }

    override fun onPushWake() {
        if (closedFlag) return // #46 residual: closed-guard, see syncAccounts.
        accounts.keys.forEach { diagnostics?.refreshRequested(it, RefreshTrigger.PUSH_WAKE) }
        if (core.isInBackground) {
            runCatching { core.enterForeground() }
        }
        if (!core.isNetworkReachable) {
            runCatching { core.isNetworkReachable = true }
        }
        accounts.forEach { (id, _) ->
            consecutive503Failures.remove(id)
            cancelRecovery(id)
            accountMeta[id]?.let { meta ->
                if (meta.useEmbeddedTailscale || isTailscaleAddress(meta.domain) || id in socksTurnBindings) {
                    onTransportRecovery(meta)
                }
            }
        }
        core.refreshRegisters()
    }

    override fun removeAll() {
        // Issue #1372: each removeAccount() detaches the native account behind
        // a bounded sign-off window and does not block the caller. Those
        // pending sign-offs are finalized (native drop) by shutdown()/close()
        // and are bounded by UNREGISTER_SIGNOFF_TIMEOUT_MS in the meantime.
        accounts.keys.toList().forEach { removeAccount(it) }
    }

    override fun reinviteActiveRelayCalls(relayKey: String) {
        if (closedFlag) return
        // #1314 fix shape (c): while an in-dialog call update is unanswered or a
        // live call is still in setup the re-INVITE sweep must not fire (RFC 3261
        // section 14.1); really broken lines still recover (gate true).
        if (!relayReboundGate()) {
            log("SOCKS+TURN relay rebound re-INVITE deferred while call update open / setup (#1314)")
            return
        }
        val matching = calls.entries.filter { (key, _) ->
            key !in endedKeys && isMatchingSocksTurnCall(key, relayKey)
        }.toList()
        matching.forEach { (key, call) ->
            val state = runCatching { call.state }.getOrNull()
            val canReinvite = state == Call.State.Connected ||
                state == Call.State.StreamsRunning ||
                state == Call.State.Paused ||
                state == Call.State.PausedByRemote
            if (!canReinvite) return@forEach
            runCatching {
                val params = core.createCallParams(call) ?: call.currentParams
                // Issue #50: never drop mandatory encryption on re-INVITE.
                requiredByKey[key]?.let { params.mediaEncryption = toLinphoneEncryption(it) }
                val rc = call.update(params)
                if (rc == 0) {
                    // #1314: this re-INVITE transaction is open until a settled
                    // callback; while it is unanswered no registration teardown.
                    markOurCallUpdate(key)
                    log("SOCKS+TURN relay rebound — sent re-INVITE")
                } else {
                    log("SOCKS+TURN re-INVITE send failed rc=$rc")
                }
            }.onFailure { err ->
                log("SOCKS+TURN re-INVITE error: ${err.javaClass.simpleName}")
            }
        }
    }

    override fun terminateRelayCallsOnFailure(relayKey: String, reason: String) {
        if (closedFlag) return
        val matchingKeys = calls.keys.filter { key ->
            key !in endedKeys && isMatchingSocksTurnCall(key, relayKey)
        }.toList()
        matchingKeys.forEach { key ->
            // Category-only log: never echo relayKey or raw reason.
            log("SOCKS+TURN media relay lost — terminating call (fail-closed)")
            finishCall(key, "TURN media relay lost")
            hangup(key)
        }
    }

    /** The SDK's own no-RTP limits in seconds (running, on hold), kept while they are off. */
    private var sdkSilenceLimits: Pair<Int, Int>? = null

    override fun setHangUpOnSilence(enabled: Boolean) {
        if (closedFlag) return
        val saved = sdkSilenceLimits
        if (enabled && saved != null) {
            core.nortpTimeout = saved.first
            core.nortpOnholdTimeout = saved.second
            sdkSilenceLimits = null
        } else if (!enabled && saved == null) {
            sdkSilenceLimits = core.nortpTimeout to core.nortpOnholdTimeout
            core.nortpTimeout = NO_SILENCE_HANGUP_SEC
            core.nortpOnholdTimeout = NO_SILENCE_HANGUP_SEC
        }
    }

    private fun isMatchingSocksTurnCall(callKey: String, relayKey: String): Boolean {
        val (accountId, binding) = callSocksTurnBindingByKey[callKey] ?: return false
        return SocksTurnRelayPolicy.matchesRelayKey(
            relayKey = relayKey,
            accountId = accountId,
            route = binding.route,
            turn = binding.turn,
        )
    }

    /**
     * Issue #46 terminal close. UNVERIFIED-ON-DEVICE: the SDK methods
     * used here (`Core.terminateAllCalls`, `Core.removeListener`,
     * `Core.stop`) are javap-verified against the cached
     * linphone-sdk-android 5.4.129 AAR, but stop sequencing, thread
     * exit and quiescence are not proven on a handset. Do not treat
     * this as device-verified shutdown.
     *
     * Chosen order (each step isolated, mirroring the Baresip
     * release() precedent, so one failure cannot skip the rest):
     * cancel recovery runnables + pending Bluetooth retry ->
     * terminateAllCalls() -> removeAll() -> removeListener() ->
     * stop() -> closedFlag = true LAST.
     *
     * The flag is last on purpose: terminateAllCalls may synchronously
     * fire End callbacks, and those must reach finishCall (whose
     * endedKeys tombstone gives exactly-once onCallEnded) before the
     * listener guard starts dropping coreListener callbacks. Callbacks
     * after the flag is set are dropped at the coreListener entry.
     *
     * Return value: true only when this instance is now terminally
     * closed. The completing call returns false when stop() failed
     * (coordinator aborts disposal, unchanged); any repeat call once
     * closedFlag is set returns true (idempotent). If stop() threw,
     * the instance is still marked closed (listener detached, accounts
     * removed) so it remains terminal, but the completing call returns
     * false instead of replacing a possibly still-running core. If a
     * shutdown is already in progress (re-entrant call from a
     * callback during termination), returns false.
     *
     * One-shot: same-instance restart after stop() (calling
     * core.start() again) is unverified and not promised; a fresh
     * start means a new LinphoneEngine instance.
     */
    override fun shutdown(): Boolean {
        if (closedFlag) return true
        if (shutdownInProgress) return false
        shutdownInProgress = true
        try {
            runCatching {
                recoveryRunnables.keys.toList().forEach { cancelRecovery(it) }
                // Issue #755: drop the scheduled keepalive tick with the engine.
                keepaliveRunnable?.let { mainHandler.removeCallbacks(it) }
                keepaliveRunnable = null
                // #866: no liveness bookkeeping survives the engine.
                keepaliveLastTrafficMs.clear()
                keepaliveDeadReported.clear()
                keepaliveProbeUptimeMs.clear()
            }
            runCatching { cancelBluetoothRetry() }
            runCatching { bluetoothLinkWait.cancel() }
            runCatching { cancelPlayerRebuild() }
            runCatching { clearSelectedCommDevice() }
            runCatching {
                captureProbeExecutor?.shutdownNow()
                captureProbeExecutor = null
            }
            runCatching { unregisterBluetoothCommDeviceListener() }
            runCatching { encryptionSettleRunnables.keys.toList().forEach { cancelEncryptionHold(it) } }
            runCatching { encryptionTerminateRunnables.keys.toList().forEach { cancelEncryptionHold(it) } }
            runCatching { tapBridge?.disable() }
            tapBridge = null
            tapSinks.clear()
            tapRunningKeys.clear()
            // #845: drop any lab file audio before the core goes away and
            // make sure the process-global file mode is off either way.
            labAudioTeardown()
            runCatching { core.terminateAllCalls() }
            // Issue #755: this teardown ends every transport by lifetime, not policy.
            runCatching { diagnostics?.engineShutdown("linphone") }
            // Issue #1372: cancel any sign-off task that has not fired, flush
            // what liblinphone still queues with one bounded iterate(), then
            // removeAll() and finalize the pending native drops. Shutdown is
            // terminal, so no sign-off is owed afterwards; none of this blocks
            // beyond the existing shutdown work.
            runCatching {
                pendingUnregisterRunnables.keys.toList().forEach { id ->
                    pendingUnregisterRunnables[id]?.let { mainHandler.removeCallbacks(it) }
                }
                dropAllRetainedSignoffAuth()
                pendingUnregisters.clear()
                pendingUnregisterRunnables.clear()
            }
            runCatching { core.iterate() }
            runCatching { removeAll() }
            runCatching { finalizePendingUnregisters() }
            runCatching { core.removeListener(coreListener) }
            val stopSucceeded = runCatching { core.stop() }.isSuccess
            // Set LAST: drops every coreListener callback after this point.
            closedFlag = true
            if (stopSucceeded) {
                // Single category-only success line (issue #46 fix E,
                // folded into B): engine token + category only, no
                // account/call identifiers.
                log("engine shutdown engine=linphone category=terminal")
            }
            return stopSucceeded
        } finally {
            shutdownInProgress = false
        }
    }

    private fun addAccount(
        acc: SipAccount,
        fields: List<Any>,
        embeddedRelayPort: Int? = null,
        contactUriParams: String = "",
        routeSpec: SignalingRoute.Spec,
        viaSocks: Boolean = false,
        socksTurnBinding: SocksTurnBinding? = null,
    ) {
        val user = acc.cleanUser
        // Relay branch keeps the loopback server address; routeSpec was still
        // computed (and gated above) for validation and tlsServerName. No
        // per-account server-name override exists in these params yet (#52).
        val serverUri = if (embeddedRelayPort != null && embeddedRelayPort > 0) {
            // Loopback leg is plaintext even for TLS accounts (issue #377):
            // the bridge terminates TLS there, re-encrypts with verified
            // TLS to the remote, and runs SDP/RTP media relaying on the
            // decrypted stream (blind TLS tunneling left c=127.0.0.1 and
            // RX=0). Plaintext never leaves the device process.
            val relayTransport = when (routeSpec.transport) {
                SipTransport.TCP -> "tcp"
                SipTransport.TLS -> "tcp"
                SipTransport.UDP -> "udp"
            }
            "sip:127.0.0.1:$embeddedRelayPort;transport=$relayTransport"
        } else {
            serverUriOf(routeSpec)
        }
        // Identity and auth realm from the descriptor (issue #51), never the
        // raw stored domain: a scheme prefix, embedded port or bracketed
        // IPv6 domain must not leak into the identity URI or auth domain.
        val identity = factory.createAddress(linphoneIdentityUri(user, routeSpec))
        val server = factory.createAddress(serverUri)
        if (identity == null || server == null) {
            listener.onRegistrationChanged(
                AccountStatus(acc.id, RegistrationState.ERROR, "Invalid SIP address")
            )
            log("invalid identity/server address")
            return
        }
        // Issue #516: From display name is the per-account Caller ID name,
        // NOT the line label. Empty = no display name (carrier/CNAM decides).
        val callerIdName = sanitizeCallerIdName(acc.callerIdName)
        if (callerIdName.isNotBlank()) {
            identity.setDisplayName(callerIdName)
        }

        core.findAuthInfo(null, user, routeSpec.identityHost)?.let { core.removeAuthInfo(it) }
        val authUser = acc.authUsername.trim().ifBlank { null }
        val authInfo = factory.createAuthInfo(user, authUser, acc.password, null, null, routeSpec.identityHost)
        core.addAuthInfo(authInfo)

        val params = core.createAccountParams()
        params.identityAddress = identity
        params.serverAddress = server
        params.isRegisterEnabled = true
        params.expires = acc.registerExpirySec.coerceIn(60, 120)
        val droppedOrClampedFields = SignalingRoute.droppedOrClampedFields(acc, SipEngineKind.LINPHONE)
        if (droppedOrClampedFields.isNotEmpty()) {
            val fieldNames = droppedOrClampedFields.sorted().joinToString(",")
            log("account route fields not applied by this engine: $fieldNames")
        }
        params.setPushNotificationAllowed(false)
        params.isOutboundProxyEnabled = true
        if (contactUriParams.isNotBlank()) {
            params.contactUriParameters = contactUriParams
        }

        val viaSocksTurn = socksTurnBinding != null
        // SOCKS(+TURN)-bound accounts are not tailnet accounts even if a host
        // looks tailnet-shaped: per-account path binding.
        val isTailnet = !viaSocks && (routeSpec.requiresRelay ||
            isTailscaleAddress(routeSpec.routeHostBare) ||
            isTailscaleAddress(routeSpec.identityHost))
        when (SocksTurnRelayPolicy.natMode(viaSocksTurn, isTailnet, isLocalAddress(routeSpec.identityHost))) {
            SocksTurnRelayPolicy.MediaNatMode.PLUGIN_RELAY_NO_STUN_ICE -> {
                // Plugin-relayed SOCKS+TURN account: explicitly disable STUN and
                // ICE (no stun.zadarma.com); the Go plugin owns TURN relaying on
                // 127.0.0.1:<loopbackPort>. Never touches Core-global forced ICE.
                val natPolicy = core.createNatPolicy()
                natPolicy.stunServer = null
                natPolicy.setStunEnabled(false)
                natPolicy.setIceEnabled(false)
                params.natPolicy = natPolicy
                log("SOCKS+TURN plugin active — STUN/ICE disabled")
            }
            SocksTurnRelayPolicy.MediaNatMode.DIRECT_WITH_STUN -> {
                val natPolicy = core.createNatPolicy()
                natPolicy.stunServer = "stun.zadarma.com"
                natPolicy.setStunEnabled(true)
                natPolicy.setIceEnabled(false)
                params.natPolicy = natPolicy
            }
            SocksTurnRelayPolicy.MediaNatMode.LOCAL_OR_TAILNET_DIRECT -> {
                if (isTailnet) {
                    log("Tailscale mesh active — direct RTP (STUN disabled)")
                }
            }
        }

        val linAccount = core.createAccount(params)
        core.addAccount(linAccount)

        accounts[acc.id] = linAccount
        accountMeta[acc.id] = acc
        // Issue #755: per-account route/expiry record for tunnel correlation.
        diagnostics?.accountApplied("linphone", acc)
        registrationFields[acc.id] = fields
        registrationEvidence.remove(acc.id)
        if (embeddedRelayPort != null && embeddedRelayPort > 0) {
            relayedAccountIds.add(acc.id)
        } else {
            relayedAccountIds.remove(acc.id)
        }
        if (socksTurnBinding != null) {
            socksTurnBindings[acc.id] = socksTurnBinding
        } else {
            socksTurnBindings.remove(acc.id)
        }

        // Attribution (issue #52/#53): type + host class only, never the host
        // or password values. Loopback leg is plaintext inside the process;
        // the network plugin owns verified TLS + TURN on the remote leg.
        val proxyAttribution = routeSpec.proxy?.let {
            " proxy=" + it.type.name + "/" + SignalingRoute.hostClass(it.hostBare)
        } ?: ""
        if (embeddedRelayPort != null && embeddedRelayPort > 0) {
            val via = when {
                viaSocksTurn -> "REGISTER via SOCKS+TURN plugin (loopback)"
                viaSocks -> "REGISTER via SOCKS plugin (loopback)"
                else -> "REGISTER via tsnet (relay)"
            }
            log(via + proxyAttribution)
        } else {
            log("REGISTER queued" + proxyAttribution)
        }
        listener.onRegistrationChanged(AccountStatus(acc.id, RegistrationState.REGISTERING))
    }

    private fun removeAccount(id: String) {
        // Issue #755: the app itself ends this account's transport.
        diagnostics?.accountRemoved(id)
        pendingRebuilds.remove(id)
        cancelRecovery(id)
        consecutive503Failures.remove(id)
        relayedAccountIds.remove(id)
        registrationEvidence.remove(id)
        socksTurnBindings.remove(id)
        // #866: the liveness episode ends with the account. Clear all three
        // maps here instead of relying on the next tick's retainAll prune:
        // a re-added account with the same id must never inherit a stale
        // probe marker (instant false DEAD) or a stuck dead flag.
        keepaliveLastTrafficMs.remove(id)
        keepaliveDeadReported.remove(id)
        keepaliveProbeUptimeMs.remove(id)
        val linAccount = accounts.remove(id) ?: return
        val prevMeta = accountMeta.remove(id)
        registrationFields.remove(id)
        // Issue #1372: the local delete is complete here — the account is out
        // of accounts/accountMeta/registrationFields and UNREGISTERED is
        // emitted below before this method returns. Only the native object is
        // kept alive briefly so liblinphone can emit the sign-off REGISTER
        // (Expires: 0, RFC 3261 10.2.2) before core.removeAccount().
        // isRegisterEnabled=false together with expires=0 queues liblinphone's
        // own unregister on the next core iterate; the native account must stay
        // alive long enough for that update to send the REGISTER Expires: 0.
        runCatching {
            val params = linAccount.params.clone()
            if (params.isRegisterEnabled) {
                params.isRegisterEnabled = false
                params.expires = 0
                linAccount.params = params
            }
        }
        // The queued sign-off is sent by liblinphone's registration update; if
        // the stack refuses it (or the engine is closed), drop the native
        // account immediately, as before.
        val signoffQueued = if (closedFlag) {
            false
        } else {
            runCatching { linAccount.refreshRegister() }.isSuccess
        }
        if (signoffQueued) {
            schedulePendingUnregister(id, linAccount)
        } else {
            runCatching { core.removeAccount(linAccount) }
        }
        // Remove stale AuthInfo for the old username/authUser so editing a SIP number
        // can never leave previous credentials active in liblinphone Core.
        // Descriptor identity host (issue #51): liblinphone AuthInfo domains
        // are bare hosts, so a stored domain with scheme/port/brackets must
        // be normalized or stale-auth cleanup silently misses (and old
        // credentials survive an account edit). Raw fallback when refused.
        val oldDomain = (prevMeta?.let { SignalingRoute.resolve(it) } as? SignalingRoute.Spec)
            ?.identityHost
            ?: prevMeta?.domain?.trim()
            ?: runCatching { linAccount.params.identityAddress?.domain }.getOrNull().orEmpty()
        val oldUsers = buildSet {
            prevMeta?.cleanUser?.takeIf { it.isNotBlank() }?.let { add(it) }
            prevMeta?.authUsername?.trim()?.takeIf { it.isNotBlank() }?.let { add(it) }
            runCatching { linAccount.params.identityAddress?.username }.getOrNull()
                ?.takeIf { it.isNotBlank() }?.let { add(it) }
        }
        val staleAuths = mutableListOf<AuthInfo>()
        if (oldUsers.isNotEmpty() && oldDomain.isNotBlank()) {
            val activeKeys = accountMeta.values.flatMap { m ->
                val d = ((SignalingRoute.resolve(m) as? SignalingRoute.Spec)?.identityHost
                    ?: m.domain.trim()).lowercase()
                listOfNotNull(
                    m.cleanUser.takeIf { it.isNotBlank() }?.let { "$it@$d" },
                    m.authUsername.trim().takeIf { it.isNotBlank() }?.let { "$it@$d" }
                )
            }.toSet()
            core.authInfoList.forEach { info ->
                val infoDomain = info.domain.orEmpty().trim()
                if (!infoDomain.equals(oldDomain, ignoreCase = true)) return@forEach
                val u = info.username.orEmpty()
                val uid = info.userid.orEmpty()
                val matchesOld = u in oldUsers || uid in oldUsers
                val stillUsed = "$u@${infoDomain.lowercase()}" in activeKeys ||
                    (uid.isNotBlank() && "$uid@${infoDomain.lowercase()}" in activeKeys)
                if (matchesOld && !stillUsed) {
                    staleAuths.add(info)
                }
            }
        }
        // Issue #1372 follow-up: when a sign-off is queued the stale AuthInfo
        // (this deleted line's login context, and only it) is retained until
        // the sign-off completes so the stack can repeat the REGISTER with
        // credentials after a 401 challenge; dropSignoffAuth removes them at
        // completion/timeout/re-add/shutdown. Without a queued sign-off the
        // stale AuthInfo leaves at once, as before. Unrelated accounts' AuthInfo
        // (stillUsed) is never retained and never removed here.
        if (signoffQueued) {
            pendingSignoffAuthInfos[id] = staleAuths.toList()
        } else {
            staleAuths.forEach { runCatching { core.removeAuthInfo(it) } }
        }
        listener.onRegistrationChanged(AccountStatus(id, RegistrationState.UNREGISTERED))
    }

    // Issue #1372: keep a native Account alive for a bounded window so the
    // queued REGISTER Expires: 0 can reach the registrar. finalizePendingUnregister
    // is idempotent and is the single way the native drop is performed early
    // (re-add) or on shutdown.
    private fun schedulePendingUnregister(id: String, linAccount: Account) {
        // A previous sign-off for this id may still be owed: finalize it so the
        // newest refreshRegister wins and no old native object outlives the swap.
        finalizePendingUnregister(id)
        val runnable = Runnable {
            // The task may have been finalized (or replaced) while queued.
            if (pendingUnregisters[id] !== linAccount) return@Runnable
            finalizePendingUnregister(id)
        }
        pendingUnregisters[id] = linAccount
        pendingUnregisterRunnables[id] = runnable
        mainHandler.postDelayed(runnable, UNREGISTER_SIGNOFF_TIMEOUT_MS)
    }

    private fun finalizePendingUnregister(id: String) {
        val linAccount = pendingUnregisters.remove(id)
        pendingUnregisterRunnables.remove(id)?.let { mainHandler.removeCallbacks(it) }
        dropSignoffAuth(id)
        if (linAccount != null) runCatching { core.removeAccount(linAccount) }
    }

    private fun finalizePendingUnregisters() {
        (pendingUnregisters.keys + pendingSignoffAuthInfos.keys).toSet()
            .forEach { finalizePendingUnregister(it) }
    }

    // Issue #1372 follow-up: a deleted line's sign-off REGISTER Expires: 0
    // answered 401 must be repeatable with credentials by the stack (RFC 3261
    // 22.2). While the sign-off is owed, watch only that pending account:
    // Cleared (unregister 200) completes it, a 401 challenge re-arms the bounded
    // window for the authenticated retry (bounded retries, cap
    // SIGN_OFF_AUTH_EXTENSIONS_MAX), any other terminal failure drops the
    // retained context. Nothing is published: the deleted line already
    // reported UNREGISTERED locally.
    private fun observePendingSignoff(account: Account, state: LinRegState) {
        val id = pendingUnregisters.entries.firstOrNull { it.value === account }?.key ?: return
        when (state) {
            LinRegState.Cleared -> finalizePendingUnregister(id)
            LinRegState.Failed -> {
                val code = runCatching { account.errorInfo?.protocolCode }.getOrNull() ?: 0
                if (code == 401) extendPendingSignoff(id) else finalizePendingUnregister(id)
            }
            else -> Unit
        }
    }

    private fun extendPendingSignoff(id: String) {
        val runnable = pendingUnregisterRunnables[id] ?: return
        val extensions = (pendingSignoffAuthExtensions[id] ?: 0) + 1
        if (extensions > SIGN_OFF_AUTH_EXTENSIONS_MAX) {
            finalizePendingUnregister(id)
            return
        }
        pendingSignoffAuthExtensions[id] = extensions
        mainHandler.removeCallbacks(runnable)
        mainHandler.postDelayed(runnable, UNREGISTER_SIGNOFF_TIMEOUT_MS)
    }

    // Issue #1372 follow-up: drop the retained login context of a deleted
    // line once its sign-off can no longer need it (completed, timed out,
    // re-added, shutdown). Id-only bookkeeping: credential fields are never
    // read or logged here.
    private fun dropSignoffAuth(id: String) {
        pendingSignoffAuthExtensions.remove(id)
        pendingSignoffAuthInfos.remove(id)?.forEach { runCatching { core.removeAuthInfo(it) } }
    }

    private fun dropAllRetainedSignoffAuth() {
        pendingSignoffAuthInfos.keys.toList().forEach { dropSignoffAuth(it) }
    }

    private fun cancelRecovery(id: String) {
        recoveryRunnables.remove(id)?.let { mainHandler.removeCallbacks(it) }
    }

    private fun scheduleTransientRecovery(id: String, code: Int) {
        if (accountMeta[id] == null) return
        // Never double-schedule or burn through attempts when liblinphone emits multiple Failed callbacks in one burst
        if (recoveryRunnables.containsKey(id)) return

        val attempt = (consecutive503Failures[id] ?: 0) + 1
        consecutive503Failures[id] = attempt

        // Issue #755: first recovery attempt is immediate; later attempts
        // compose with the shared backoff ladder (single source:
        // TransportLivenessPolicy, historical 3/6/12/20/30s values).
        //
        // Retry forever at the capped interval. Registration is soft state:
        // RFC 3261 §10.2.4 "Each UA is responsible for refreshing the
        // bindings that it has previously established" and "The UA then
        // issues a REGISTER request for each of its bindings before the
        // expiration interval has elapsed". RFC 5626 §4.4: "Keep-alives are
        // used for refreshing NAT/firewall bindings and detecting flow
        // failure" and "If a flow with a registration has failed, the UA
        // follows the procedures in Section 4.2 to form a new flow to
        // replace the failed one." Giving up after a fixed number of tries
        // strands a cold start that has never registered (the keepalive
        // probe is anchored on a prior success) until the user acts.
        log(linphoneRecoveryLogLine(code, attempt, linphoneRecoveryJitterMs(id)))
        scheduleRecovery(id, code, attempt)
    }

    /**
     * Posts one recovery rung. The first
     * [TransportLivenessPolicy.REREGISTER_FAST_ATTEMPTS] rungs are
     * callback-driven (the next rung is scheduled by the next Failed
     * callback, preserving the 0/3/6/12/20/30 s ladder). Beyond them the rung
     * re-arms itself: a dropped callback or a throwing refresh must never end
     * the retry chain, and a pending rung keeps the keepalive tick out of the
     * way so the chain is the only sender. The chain re-arms every cap, even
     * if the previous transaction is still pending (SIP Timer F 32 s), so at
     * most one superseded REGISTER can overlap; belle-sip ignores the
     * superseded transaction events.
     */
    private fun scheduleRecovery(id: String, code: Int, attempt: Int) {
        val delayMs = TransportLivenessPolicy.reregisterDelayMs(attempt, linphoneRecoveryJitterMs(id))
        val task = Runnable {
            recoveryRunnables.remove(id)
            if (closedFlag) return@Runnable // #46 residual: no work after close.
            val currentMeta = accountMeta[id] ?: return@Runnable
            val currentAcc = accounts[id] ?: return@Runnable
            if (currentAcc.state == LinRegState.Ok) return@Runnable

            if (core.isInBackground) runCatching { core.enterForeground() }
            if (!core.isNetworkReachable) runCatching { core.isNetworkReachable = true }
            // Rebind repair: every fast rung, then one every
            // [CAPPED_REBIND_EVERY] capped rungs (~5 min), never a relay
            // teardown every 30 s.
            if (linphoneShouldRebind(attempt)) {
                onTransportRecovery(currentMeta)
            }
            runCatching { currentAcc.refreshRegister() }

            val retry = linphoneCappedRetry(
                attempt = attempt,
                code = currentAcc.errorInfo?.protocolCode ?: code,
                accountPresent = accountMeta.containsKey(id),
                coreStateIsOk = currentAcc.state == LinRegState.Ok,
                jitterMs = linphoneRecoveryJitterMs(id),
            ) ?: return@Runnable
            consecutive503Failures[id] = retry.nextAttempt
            log(retry.logLine)
            scheduleRecovery(id, code, retry.nextAttempt)
        }
        recoveryRunnables[id] = task
        mainHandler.postDelayed(task, delayMs)
    }

    /**
     * Issue #755: scheduled keepalive/liveness tick. Every
     * [TransportLivenessPolicy.KEEPALIVE_INTERVAL_MS] each established
     * account gets (a) an end-to-end REGISTER probe when due — the REGISTER
     * on the existing transport doubles as keepalive and as the only
     * end-to-end liveness proof observable here (the SDK-native CRLF
     * keepalive enabled in init keeps the connection warm underneath but
     * surfaces no failure to the app on the embedded-relay loopback leg);
     * and (b) the honest dead-transport state only when that probe is
     * actually failed (#866: an unanswered probe past Timer F while
     * liblinphone still says Ok) — the UI can then never show
     * "Online • OK" for a transport known dead. Age alone only probes:
     * see [linphoneKeepaliveTickAction]. Runs on the main handler, like
     * the recovery runnables.
     */
    private fun scheduleKeepaliveTick() {
        if (closedFlag) return
        val task = Runnable {
            keepaliveRunnable = null
            if (closedFlag) return@Runnable
            runCatching { keepaliveTick() }
            scheduleKeepaliveTick()
        }
        keepaliveRunnable = task
        mainHandler.postDelayed(task, TransportLivenessPolicy.KEEPALIVE_INTERVAL_MS)
    }

    // #834: redraw counts keep rising on a frozen picture, so log what the
    // engine itself measured. Runs until the call is gone; quiet without video.
    private fun scheduleVideoStatsLog(key: String) {
        mainHandler.postDelayed({
            val call = calls[key]
            if (closedFlag || key in endedKeys || call == null) {
                videoStatsLogKeys.remove(key)
                videoFrameAskedKeys.remove(key)
                videoFrameSeenKeys.remove(key)
                keyFrameArmResults.remove(key)
                return@postDelayed
            }
            runCatching { logVideoStats(key, call) }
            probeVideoFrames(key)
            runCatching { checkVideoCodecs(key, call) }
                .onFailure { log("Video codec check failed: ${it.javaClass.simpleName}") }
            // #819: the SDK's own key-frame interval is 20 s and has no setting.
            // Without negotiated feedback the far end may be unable to ask, so
            // its picture must not stay frozen longer than this 5 s tick.
            if (call.state == Call.State.StreamsRunning && call.currentParams?.isVideoEnabled == true) {
                runCatching { videoFeedback?.sendKeyFrame(call.nativePointer) }
                // #819: re-arm from the tick every time. Native arm is
                // idempotent and now only ever touches the fresh live decoder
                // (never a destroyed previous one), so this also heals a
                // stream/decoder rebuilt without a new StreamsRunning.
                // Logging fires only when the arm result changes.
                armKeyFrameRequests(call)
            }
            scheduleVideoStatsLog(key)
        }, VIDEO_STATS_LOG_INTERVAL_MS)
    }

    // #819: every StreamsRunning can bring a new video stream (upgrade, resume,
    // re-INVITE), so arm again each time; the native side never doubles it.
    // The 5 s tick also re-arms (see scheduleVideoStatsLog). The result is
    // cached per call key so the log fires only when it actually changes.
    private fun armKeyFrameRequests(call: Call) {
        if (call.currentParams?.isVideoEnabled != true) return
        val result = runCatching { videoFeedback?.armKeyFrameRequests(call.nativePointer) }.getOrNull()
        val key = keyOf(call)
        if (key != null && result != null) {
            val previous = keyFrameArmResults.put(key, result)
            if (previous == result) return // same arm result as before: no log
        }
        val how = when (result) {
            PcmTapNative.KEY_FRAME_ARMED -> "info+pli"
            PcmTapNative.KEY_FRAME_NEGOTIATED -> "negotiated"
            else -> "info"
        }
        log("video key-frame requests by=$how category=video")
    }

    /** #819: drop the key-frame decoder callback's arm so its native pointer cannot dangle at call end. */
    private fun unarmKeyFrameRequests(call: Call) {
        runCatching { videoFeedback?.unarmKeyFrameRequests(call.nativePointer) }
    }

    /**
     * #819: asks the decoder for its next frame, as long as the picture is on
     * screen. [onNextVideoFrameDecoded][CallListenerStub.onNextVideoFrameDecoded]
     * answers once per request and asks again after a pause; the 5 s tick keeps
     * this alive when a rebuilt decoder forgot the request.
     */
    private fun probeVideoFrames(key: String) {
        val call = calls[key] ?: return
        if (closedFlag || key in endedKeys) return
        val probe = videoFrameProbes.getOrPut(key) { VideoFrameProbe() }
        if (!videoPictureExpected(call)) return probe.pause()
        probe.onRequested(SystemClock.elapsedRealtime())
        runCatching { call.requestNotifyNextVideoFrameDecoded() }
    }

    private fun videoPictureExpected(call: Call): Boolean =
        videoWindows.remoteBound && call.state == Call.State.StreamsRunning && receivesVideo(call) &&
            // A PBX agrees to video before the other person does.
            keyOf(call)?.let(videoUpgradeWatch::isWatching) != true

    private fun onVideoFrameProbed(key: String) {
        videoFrameProbes[key]?.onDecoded(SystemClock.elapsedRealtime())
        mainHandler.postDelayed({ probeVideoFrames(key) }, VideoFrameProbe.REQUEST_INTERVAL_MS)
    }

    private fun receivedVideoSize(key: String, params: CallParams?): Pair<Int, Int>? {
        val size = params?.receivedVideoDefinition?.let { LinphoneStatsMapping.previewSize(it.width, it.height) }
        if (size != null) videoReceivedSizes[key] = size
        return size ?: videoReceivedSizes[key]
    }

    /**
     * Not `Call.getRecordVolume()`: it stayed at -120 dB on the called side of a
     * call whose other end clearly heard the microphone (24 December 2026).
     */
    private fun micSilencedByAndroid(): Boolean? {
        // isClientSilenced needs API 29 (CaptureEnergyProbe.kt); below it the
        // platform has no client-silenced concept, so stay honestly null.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return runCatching {
            // any, not all: activeRecordingConfigurations spans every app
            // (no public per-client uid to isolate ours with), and in the
            // documented case — another app holds the microphone so ours is
            // silenced while theirs is not — `all` would read false forever
            // and MICROPHONE_SILENT would never fire. With `any`, a foreign
            // silenced recording during our call could false-positive; that
            // needs a second VOICE_COMMUNICATION client silenced while ours
            // is not, which the platform arbitration makes rare.
            appContext.getSystemService(AudioManager::class.java).activeRecordingConfigurations
                .filter { it.clientAudioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION }
                .takeIf { it.isNotEmpty() }
                ?.any { it.isClientSilenced }
        }.getOrNull()
    }

    private fun videoStreamStats(key: String, call: Call, stats: CallStats): VideoStreamStats {
        val params = call.currentParams
        val sent = params?.sentVideoDefinition
        return VideoStreamStats(
            packetsReceived = stats.rtpPacketRecv.toLong().coerceAtLeast(0L),
            packetsSent = stats.rtpPacketSent.toLong().coerceAtLeast(0L),
            downloadKbps = stats.downloadBandwidth.coerceAtLeast(0f),
            uploadKbps = stats.uploadBandwidth.coerceAtLeast(0f),
            lossRxPercent = stats.localLossRate.coerceAtLeast(0f),
            lossTxPercent = stats.receiverLossRate.coerceAtLeast(0f),
            jitterMs = (stats.senderInterarrivalJitter * 1000f).coerceAtLeast(0f),
            receivedFps = params?.receivedFramerate?.coerceAtLeast(0f),
            captureFps = params?.sentFramerate?.coerceAtLeast(0f),
            receivedSize = receivedVideoSize(key, params),
            sentSize = sent?.let { LinphoneStatsMapping.previewSize(it.width, it.height) },
            flow = videoFrameProbes[key]?.takeIf { videoPictureExpected(call) }
                ?.flow(SystemClock.elapsedRealtime()),
            farReportAgeMs = farReportAge.observe(
                "$key/video",
                tuple = listOf(stats.receiverLossRate, stats.receiverInterarrivalJitter),
            ),
        )
    }

    private fun logVideoStats(key: String, call: Call) {
        val asked = videoFrameAskedKeys.remove(key)
        val seen = videoFrameSeenKeys.remove(key)
        if (call.state != Call.State.StreamsRunning) return
        val params = call.currentParams ?: return
        if (!params.isVideoEnabled) return
        // The SDK's frame rate can stay at its last value after decoding stops
        // (VP8), so also ask whether any frame decodes before the next line.
        call.requestNotifyNextVideoFrameDecoded()
        videoFrameAskedKeys.add(key)
        val codec = params.usedVideoPayloadType?.mimeType.orEmpty()
        val sent = params.sentVideoDefinition
        log(
            LinphoneStatsMapping.videoStatsLine(
                codec = codec,
                newFrame = if (asked) seen else null,
                receivedFps = params.receivedFramerate,
                captureFps = params.sentFramerate,
                receivedSize = receivedVideoSize(key, params),
                sentSize = sent?.let { LinphoneStatsMapping.previewSize(it.width, it.height) },
                decoder = videoCodecs.describe(encoder = false),
                encoder = videoCodecs.describe(encoder = true),
            )
        )
    }

    private fun keepaliveTick() {
        // #1314: a postponed removal/rebuild must be applied once its call
        // ended even if the terminal call-state callback was missed - post-call
        // cleanup cannot depend on callback timing. The tick is the engine's
        // periodic heartbeat (30 s); the drain is posted exactly like the
        // call-state path so a re-entrant SDK callback cannot re-enter it
        // mid-removal. A line that still has a live call is kept by the drain.
        if (pendingRemovals.isNotEmpty() || pendingRebuilds.isNotEmpty()) {
            mainHandler.post {
                drainPendingRebuilds()
                drainRemovals()
            }
        }
        // Prune bookkeeping for accounts removed since the last tick.
        keepaliveLastTrafficMs.keys.retainAll(accounts.keys)
        keepaliveDeadReported.retainAll(accounts.keys)
        keepaliveProbeUptimeMs.keys.retainAll(accounts.keys)
        keepaliveExplicitFailure.keys.retainAll(accounts.keys)
        // Two clocks, on purpose (#866): the age anchor is a monotonic
        // wall-clock (elapsedRealtime counts CPU sleep), while the in-flight
        // probe timeout is measured on uptimeMillis, which stops during deep
        // sleep. A tick deferred by sleep may therefore see a stale age (it
        // probes) but can never age a probe into a false dead verdict.
        val now = SystemClock.elapsedRealtime()
        val nowUptime = SystemClock.uptimeMillis()
        for ((id, acc) in accounts.entries.toList()) {
            val action = linphoneKeepaliveTickAction(
                lastSuccessfulTrafficMs = keepaliveLastTrafficMs[id] ?: 0L,
                nowMs = now,
                nowUptimeMs = nowUptime,
                coreStateIsOk = acc.state == LinRegState.Ok,
                deadAlreadyReported = id in keepaliveDeadReported,
                // One retry owner: while a recovery rung is queued it sends
                // the REGISTER; the tick only keeps the dead verdict.
                recoveryPending = recoveryRunnables.containsKey(id),
                probeInFlightUptimeMs = keepaliveProbeUptimeMs[id] ?: 0L,
                failure = keepaliveExplicitFailure[id],
            )
            if (action.reportDead) {
                keepaliveDeadReported.add(id)
                val honest = TransportLivenessPolicy.honestRegistrationState(
                    RegistrationState.REGISTERED,
                    TransportLivenessPolicy.Liveness.DEAD,
                )
                listener.onRegistrationChanged(
                    AccountStatus(id, honest, TransportLivenessPolicy.DEAD_TRANSPORT_DETAIL)
                )
                log("keepalive: transport known dead; honest state published")
            }
            if (action.probe) {
                // The probe is the only end-to-end proof: a REGISTER on the
                // existing flow. Record it in flight (uptime clock) so the
                // next ticks can tell an unanswered probe from mere silence.
                // Stamp BEFORE the send: a synchronous/re-entrant concluding
                // callback (Ok/Failed clears the marker) must not be
                // resurrected by a later stamp. Remove only when it throws.
                keepaliveProbeUptimeMs[id] = nowUptime
                val sent = runCatching { acc.refreshRegister() }.isSuccess
                if (!sent) keepaliveProbeUptimeMs.remove(id)
            }
        }
    }

    /**
     * #1371: liblinphone refused an incoming INVITE before creating a Call
     * object (e.g. second call while busy / duplicated caller / too many
     * calls). It reports this as a CallLog with status EarlyAborted, dir
     * Incoming and a Busy/486 error. No IncomingReceived reaches
     * onCallStateChanged, so the coordinator's normal busy-decline path
     * would never record it. Report it so the coordinator can keep a missed
     * trace + notification. Dedupe by SIP Call-ID (retransmissions share it).
     */
    private fun handleCallLogUpdated(callLog: org.linphone.core.CallLog) {
        val dir = runCatching { callLog.dir }.getOrNull() ?: return
        if (dir != Call.Dir.Incoming) return
        val status = runCatching { callLog.status }.getOrNull() ?: return
        if (status != Call.Status.EarlyAborted) return
        val error = runCatching { callLog.errorInfo }.getOrNull()
        val reason = runCatching { error?.reason }.getOrNull()
        val protocolCode = runCatching { error?.protocolCode }.getOrNull() ?: 0
        // Refusal class filter. Busy class (486 Busy: duplicated caller, too
        // many calls) is always a before-notify refusal while a call is live;
        // liblinphone requires it, so report unconditionally. Widened class:
        // NotAcceptable 488 (empty negotiated SDP / mandatory-encryption
        // incompatible offer refused before notify dispatch) and NotAcceptable
        // code 0 (malformed/zero-stream SDP before call_received) are also
        // before-notify refusals, but they can hit an idle first call too, so
        // report them only while the engine actually holds another live call.
        // App-declined declines (post-IncomingReceived decline busy/488/603)
        // log status Aborted/Declined, never EarlyAborted, so the status gate
        // above already excludes them; no double report of the control path.
        val busyClass = reason == Reason.Busy || protocolCode == 486
        val widenedClass = !busyClass &&
            ((reason == Reason.NotAcceptable) || protocolCode == 488 || protocolCode == 0)
        val anotherCallLive = runCatching { core.calls.isNotEmpty() }.getOrDefault(false)
        if (!busyClass && !(widenedClass && anotherCallLive)) return
        val callId = runCatching { callLog.callId }.getOrNull().orEmpty()
        if (callId.isBlank()) return
        if (!reportedEarlyRefusedCallIds.add(callId)) return
        val remote = runCatching { callLog.remoteAddress }.getOrNull()
            ?: runCatching { callLog.fromAddress }.getOrNull()
        val number = runCatching { remote?.username }.getOrNull().orEmpty()
        val displayName = runCatching { remote?.displayName }.getOrNull().orEmpty()
        val name = displayName.ifBlank { number }
        val hasDisplayName = displayName.isNotBlank()
        // Resolve local account like the IncomingReceived path: prefer the To
        // address bound to a known account; never guess.
        val to = runCatching { callLog.toAddress }.getOrNull()
        val entries = accountMeta.entries.map { (id, meta) ->
            IncomingAccountBinder.Entry(
                accountId = id,
                username = meta.cleanUser,
                domain = meta.domain.trim()
            )
        }
        val resolved = IncomingAccountBinder.resolve(
            exactId = null,
            toUser = runCatching { to?.username }.getOrNull(),
            toDomain = runCatching { to?.domain }.getOrNull(),
            accounts = entries
        )
        val accountId = (resolved as? IncomingAccountBinder.Result.Exact)?.accountId.orEmpty()
        val pinnedMeta = accountId.takeIf { it.isNotBlank() }?.let { accountMeta[it] }
        val snapshot = pinnedMeta?.let { meta ->
            incomingAccountSnapshot(meta, meta.mediaEncryption)
        }
        val causeText = reason?.name.orEmpty()
        // No raw call identifier / remote phrase in logs (private diagnostics guard).
        log(
            "SIP early-refused incoming (no IncomingReceived): " +
                "cause=$causeText code=$protocolCode"
        )
        val report = Runnable {
            if (closedFlag) return@Runnable
            listener.onIncomingCallRefusedBeforeNotify(
                callId = callId,
                accountId = accountId,
                number = number,
                name = name,
                hasDisplayName = hasDisplayName,
                accountSnapshot = snapshot
            )
        }
        if (Looper.myLooper() == Looper.getMainLooper()) report.run() else mainHandler.post(report)
    }

    private fun handleRegistration(account: Account, state: LinRegState, message: String) {
        val id = accountIdOf(account) ?: return
        // Issue #755 E1 follow-up: dead-episode suppression is cleared ONLY
        // by an establishing Ok (in the branch below) — never by arbitrary
        // callbacks, whose refresh/progress evidence must not resurrect
        // Online/Registering over the honest ERROR (see publish override).
        val errInfo = account.errorInfo
        val code = errInfo?.protocolCode ?: 0
        val phrase = errInfo?.phrase.orEmpty()

        fun failureDetail(): String = registrationFailureDetail(
            code = code,
            phrase = phrase,
            message = message,
            relayActive = id in relayedAccountIds,
            relayRequested = accountMeta[id]?.useEmbeddedTailscale == true,
            embeddedTailscaleRunning = embeddedTailscaleRunningProvider(),
        )

        val evidence = (registrationEvidence[id] ?: RegistrationEvidence())
            .after(state.name, code)
        registrationEvidence[id] = evidence

        var mapped: RegistrationState
        var detail = ""
        when {
            state == LinRegState.Ok -> {
                cancelRecovery(id)
                consecutive503Failures.remove(id)
                // Issue #755: a successful registration is the last proven
                // traffic on this transport (keepalive schedule anchor).
                keepaliveLastTrafficMs[id] = SystemClock.elapsedRealtime()
                // E1 follow-up: establishing success ends the dead episode.
                keepaliveDeadReported.remove(id)
                // Acceptance 2: an establishing success is the only thing that
                // clears an explicit transport failure.
                keepaliveExplicitFailure.remove(id)
                // #866: the probe (if any) is answered; it is no longer a
                // candidate failure.
                keepaliveProbeUptimeMs.remove(id)
                mapped = RegistrationState.REGISTERED
                detail = "OK"
            }
            state == LinRegState.Progress -> mapped = RegistrationState.REGISTERING
            state.name == "Refreshing" -> {
                // Issue #492: Refreshing is a re-registration attempt, not
                // proof of registration. Only an account that has been Ok
                // and now refreshes without an error stays REGISTERED;
                // a failed (code >= 400) or never-registered refresh must
                // never flip the UI online (false "SIP Online" under a
                // captive portal / dead uplink). The last error and any
                // Failed callback are sticky so a refresh that no longer
                // carries errorInfo cannot re-affirm a failed registration
                // before a real success.
                mapped = refreshingRegistrationState(
                    code = code,
                    previouslyRegistered = evidence.registered,
                    lastErrorCode = evidence.lastErrorCode,
                    failedSinceOk = evidence.failedSinceOk,
                )
                if (mapped == RegistrationState.ERROR) {
                    detail = registrationFailureDetail(
                        code = code,
                        phrase = phrase,
                        message = message,
                        relayActive = id in relayedAccountIds,
                        relayRequested = accountMeta[id]?.useEmbeddedTailscale == true,
                        embeddedTailscaleRunning = embeddedTailscaleRunningProvider(),
                        stickyCode = evidence.lastErrorCode,
                    )
                }
            }
            state == LinRegState.Failed -> {
                mapped = RegistrationState.ERROR
                // #866: the transaction concluded with a failure; the
                // Failed path below owns the ERROR publish and the recovery
                // ladder. Drop the in-flight probe so it can never later
                // age into a second, duplicate dead verdict.
                keepaliveProbeUptimeMs.remove(id)
                // Issue #365: a direct account failing with io/503 while the
                // embedded node is RUNNING gets the remedy in the detail. This is
                // a hint only, never a route change: the relay-required refusal
                // in syncAccounts stays fail-closed and untouched.
                detail = failureDetail()
                val text = "$phrase $message".lowercase()
                val isRecoverable = code == 503 || code == 408 || code == 0 ||
                    text.contains("io error") || text.contains("unavailable") || text.contains("timeout")
                if (isRecoverable) {
                    scheduleTransientRecovery(id, code)
                }
            }
            else -> mapped = RegistrationState.UNREGISTERED
        }

        // Issue #755 E1 follow-up: during a reported dead episode, refresh/
        // progress evidence (incl. from the tick's own probe) must not
        // overwrite the honest ERROR with Online/Registering. Ok cleared
        // suppression above, so establishing successes publish normally.
        if (TransportLivenessPolicy.deadEpisodeHoldsHonestError(id in keepaliveDeadReported, mapped)) {
            mapped = RegistrationState.ERROR
            detail = TransportLivenessPolicy.DEAD_TRANSPORT_DETAIL
        }

        log("Registration ${state.name} ${if (code > 0) "$code " else ""}".trim())
        // Issue #755: engine-neutral record at the same seam the UI sees.
        diagnostics?.registrationChanged("linphone", id, mapped, detail, answered = state == LinRegState.Ok)
        // #1227: answered=true only when the server answered Ok; Refreshing
        // (mapped REGISTERED while sending) and Failed stay answered=false so
        // the coordinator never treats a send-time status as a server answer.
        listener.onRegistrationChanged(AccountStatus(id, mapped, detail, answered = state == LinRegState.Ok))
    }

    // ---------------------------------------------------------------- Calls

    /** True only while [makeEmergencyCall] places its INVITE (main thread). */
    private var emergencyDialing = false
    private var emergencyAllowUnencrypted = true
    private var emergencyAllowPathSkip = true

    override fun makeEmergencyCall(
        accountId: String,
        target: String,
        withVideo: Boolean,
        allowUnencrypted: Boolean,
        allowPathSkip: Boolean,
        onCreated: (String) -> Unit
    ): String? {
        emergencyAllowUnencrypted = allowUnencrypted
        emergencyAllowPathSkip = allowPathSkip
        emergencyDialing = true
        return try {
            makeCall(accountId, target, withVideo, onCreated)
        } finally {
            emergencyDialing = false
            emergencyAllowUnencrypted = true
            emergencyAllowPathSkip = true
        }
    }

    /** Strictly requires the exact requested accountId to exist in Linphone Core. Never falls back. */
    override fun makeCall(
        accountId: String,
        target: String,
        withVideo: Boolean,
        onCreated: (String) -> Unit
    ): String? {
        if (closedFlag) return null // #46 residual: closed-guard, see syncAccounts.
        val meta = accountMeta[accountId]
        val linAccount = accounts[accountId]
        if (meta == null || linAccount == null) {
            log("Call blocked: SIP account not registered/loaded in engine")
            return null
        }
        // Issue #50 defense in depth (syncAccounts already refuses these):
        // never place a mandatory call the engine cannot protect.
        // Emergency calls: bypass mandatory encryption if allowUnencrypted=true.
        if (!(emergencyDialing && emergencyAllowUnencrypted) && meta.mediaEncryptionMandatory &&
            (meta.mediaEncryption == SipMediaEncryption.NONE || meta.transport != SipTransport.TLS)
        ) {
            log("Call blocked: mandatory encryption cannot be enforced for this account")
            return null
        }
        // #845: keep the resolved user part for the lab call-eligibility rule
        // (outgoing echo test only); normal calls ignore it.
        val resolvedTarget = resolvedTargetOf(target, meta.identityHostBracketedOrRaw()) ?: return null
        val uri = resolvedTarget.uri
        val address = factory.createAddress(uri)
        if (address == null) {
            log("Call failed: invalid address")
            return null
        }
        val params = core.createCallParams(null)
        if (params == null) {
            log("Call failed: cannot create call params")
            return null
        }
        runCatching { core.defaultAccount = linAccount }
        params.setAccount(linAccount)
        params.mediaEncryption = toLinphoneEncryption(meta.mediaEncryption)
        val video = withVideo && refreshVideoCodecs()
        params.isVideoEnabled = video
        params.videoDirection = if (video) MediaDirection.SendRecv else MediaDirection.Inactive

        // Issue #50: after a 488 to an RTP/SAVP offer liblinphone sends the
        // INVITE again by itself with RTP/AVP (MediaSessionPrivate::failure).
        // It reads this switch when the 488 arrives, so it stays off while any
        // call that requires encryption is alive. Lines with optional
        // encryption keep the fallback.
        // An emergency call pins no requirement and may fall back to RTP/AVP
        // unless allowUnencrypted is false.
        val requiredMode = if (emergencyDialing && emergencyAllowUnencrypted) {
            null
        } else {
            EncryptionGuard.requiredEncryption(meta.mediaEncryption, meta.mediaEncryptionMandatory)
        }
        core.config.setInt(
            "sip", "retry_invite_after_offeranswer_failure",
            if ((requiredMode != null || requiredByKey.isNotEmpty()) && !(emergencyDialing && emergencyAllowUnencrypted)) 0 else 1,
        )

        // #831 outgoing earpiece leak: sample "headset wanted" BEFORE the
        // INVITE (after it, preselect/comm asserts can make wanted look
        // satisfied while the audio link is still CONNECTING). When the
        // headset profile does not yet report audio CONNECTED, ask for
        // the link now (shortens the window) and silence far-end playback
        // from INVITE until the link is up or the limit — mic untouched.
        val btWantedForDial = LabAudioRegistry.configFor(accountId) == null &&
            BluetoothAudioRoutePolicy.shouldHoldPlaybackAtCallStart(
                bluetoothWanted = BluetoothAudioRoutePolicy.bluetoothWantedForHold(
                    permissionGranted = bluetoothConnectGrantedForReassert(),
                    scoDeviceAvailable = scoDeviceAvailableForHold()
                ),
                headsetAudioConnected = bluetoothAudioConnectedNow(),
                emergencyCall = emergencyDialing
            )
        if (btWantedForDial) preselectCommDeviceForDial()
        val key = UUID.randomUUID().toString()
        if (btWantedForDial) holdLocalPlayback(key)
        // #831: an exception anywhere inside INVITE (create/bind/publish)
        // must release the armed hold before it propagates — otherwise
        // the hold strands with no gate scheduled, and because the gain
        // returns only when the LAST record goes, later calls stay silent.
        val call = try {
            invite.start(
            create = { core.inviteAddressWithParams(address, params) },
            bind = {
                calls[key] = it
                callAccountByKey[key] = accountId
                // #1314 fix (3): emergency calls never wait behind the repair pass.
                if (emergencyDialing) emergencyByKey.add(key)
                resetMicForNewCall(key)
                attachCallListener(key, it)
                requiredMode?.let { required -> requiredByKey[key] = required }
                socksTurnBindings[accountId]?.let { binding ->
                    callSocksTurnBindingByKey[key] = accountId to binding
                }
                if (!(emergencyDialing && emergencyAllowPathSkip) && accountId !in socksTurnBindings &&
                    MediaRelayGuard.requiredRelay(meta.mediaRelayPolicy)
                ) {
                    relayRequiredByKey.add(key)
                }
            },
            matches = { keyOf(it) == key },
            terminal = { it.state.isTerminal() },
                publish = { onCreated(key) }
            )
        } catch (e: Exception) {
            releaseLocalPlayback(key, "invite exception")
            throw e
        }
        if (call == null) {
            detachCallListener(key)
            calls.remove(key)
            callAccountByKey.remove(key)
            callSocksTurnBindingByKey.remove(key)
            requiredByKey.remove(key)
            relayRequiredByKey.remove(key)
            relayFirstNonRelayAtMsByKey.remove(key)
            releaseLocalPlayback(key, "invite failed")
            labAudioEnd(key)
            log("Call failed: INVITE did not create a live call")
            return null
        }
        // #845: only after the INVITE exists, and before the main looper can
        // dispatch its first media state, so the audio stream starts in the
        // SDK's file mode when this account was configured over adb AND the
        // destination is the echo test.
        // #831: schedule the release gate straight after a successful
        // INVITE, before lab/preselect work can throw and strand the
        // hold. Re-arm first (idempotent, keeps the first start time) in
        // case anything in bind released it. btWantedForDial already
        // excludes lab-configured accounts, so no labActive check here.
        if (btWantedForDial) {
            holdLocalPlayback(key)
            schedulePlaybackHoldGate(key, call)
        }
        val labActive = labAudioBegin(key, accountId, incoming = false, targetUser = resolvedTarget.user)
        // #831 preselect: same pre-media window — choose Bluetooth now so
        // the streams open once on the headset (see preselectBluetoothDevices).
        if (!labActive) preselectBluetoothDevices(key, call)
        // #831 D5: arm the debug capture probe for the PBX recorder extension
        // (the #831 uplink test). Release builds never arm it.
        if (debugBuild && resolvedTarget.user == CaptureProbePolicy.RECORDER_EXTENSION) {
            captureProbeArmedKeys.add(key)
        }
        if (video) invitedWithVideoKeys += key
        if (withVideo && !video) pendingVideoNotices[key] = VideoFailure.NO_HARDWARE_CODEC
        val modeTag = if (video) "VIDEO " else ""
        val encTag = if (meta.mediaEncryption != SipMediaEncryption.NONE) " [${meta.mediaEncryption.shortLabel}]" else ""
        log("${modeTag}INVITE queued$encTag")

        return key
    }

    private fun Call.State.isTerminal() =
        this == Call.State.Error || this == Call.State.End || this == Call.State.Released

    override fun answer(key: String, withVideo: Boolean) {
        if (closedFlag) return // #46 residual: closed-guard, see syncAccounts.
        val call = calls[key] ?: run {
            log("Answer failed: call not found")
            return
        }
        val st = call.state
        if (st != Call.State.IncomingReceived && st != Call.State.IncomingEarlyMedia) {
            log("Answer skipped: call state is ${st.name}")
            return
        }
        val (accountId, pinnedEncryption) = incomingPins[key] ?: run {
            log("Answer failed: incoming identity not pinned")
            return
        }
        // Issue #50 defense in depth (checker note: with today's INVITE-time
        // pinning both maps come from the same meta read, so this only
        // trips if a future change lets them diverge — the load-bearing
        // refusal is the syncAccounts gate; this keeps answer fail-closed
        // even so): a mandatory pin must match the pinned mode.
        val requiredPin = requiredByKey[key]
        if (requiredPin != null && pinnedEncryption != requiredPin) {
            log("Answer failed: mandatory encryption pin mismatch")
            return
        }
        resetMicForNewCall(key)
        runCatching {
            // Issue #49 residual: mode and mandatory bit both come from the
            // INVITE-time pin, never from current account meta. requiredByKey
            // holds exactly the modes pinned as mandatory when this call was
            // bound, so edits while ringing cannot change this call.
            // Issue #50: never mutate core-global encryption defaults; policy
            // is enforced per call and we fail closed if params are unavailable.
            val params = core.createCallParams(call)
            if (params == null) {
                log("Answer failed: cannot create call params")
                return@runCatching
            }
            params.isAudioEnabled = true
            val video = withVideo && refreshVideoCodecs()
            if (video) offeredVideoKeys += key
            if (withVideo && !video) pendingVideoNotices[key] = VideoFailure.NO_HARDWARE_CODEC
            params.isVideoEnabled = video
            params.videoDirection = if (video) MediaDirection.SendRecv else MediaDirection.Inactive
            if (pinnedEncryption != SipMediaEncryption.NONE) {
                params.mediaEncryption = toLinphoneEncryption(pinnedEncryption)
            }
            // #845: incoming calls are never file-fed (the guard refuses
            // before any media); they keep the normal mic and speaker.
            val labActive = labAudioBegin(key, accountId, incoming = true, targetUser = null)
            // #831 preselect: choose Bluetooth before accept opens the
            // streams, so they open once on the headset (see
            // preselectBluetoothDevices). Ringing already stopped in the
            // coordinator, so no ringtone reroutes.
            if (!labActive) preselectBluetoothDevices(key, call)
            log("Accepting SIP call (state=${st.name}, video=$video)")
            call.acceptWithParams(params)
        }.onFailure { err ->
            log("Answer error: ${err.javaClass.simpleName}")
        }
    }

    // ---------------------------------------------------------------- Video & Encryption Controls

    private val videoWindows = VideoWindowBinder(
        setRemote = { core.nativeVideoWindowId = it },
        setPreview = { core.nativePreviewWindowId = it }
    )

    override fun setVideoWindows(remoteView: Any?, previewView: Any?) {
        runCatching { videoWindows.bind(remoteView, previewView) }
        videoFrameProbes.keys.toList().forEach(::probeVideoFrames)
    }

    /**
     * #834: offers [codecs] in this order and switches every other video codec
     * off. True only when the core confirms that nothing else is left on.
     */
    private fun applyVideoCodecs(codecs: List<String>): Boolean = runCatching {
        val types = core.videoPayloadTypes
        types.forEach { it.enable(it.mimeType.uppercase() in codecs) }
        val (on, off) = types.partition { it.enabled() }
        core.setVideoPayloadTypes(
            (on.sortedBy { codecs.indexOf(it.mimeType.uppercase()) } + off).toTypedArray(),
        )
        val left = core.videoPayloadTypes.filter { it.enabled() }.map { it.mimeType.uppercase() }
        left.all { it in codecs } && (codecs.isEmpty() || left.isNotEmpty())
    }.onFailure { log("Video codec setup failed: ${it.javaClass.simpleName}") }.getOrDefault(false)

    /** Applies the current offer before video starts; false = this phone must stay on audio. */
    private fun refreshVideoCodecs(): Boolean {
        val offer = videoCodecs.offer()
        val applied = applyVideoCodecs(offer)
        if (offer.isEmpty()) log("Video not started: no hardware codec")
        return applied && offer.isNotEmpty()
    }

    /** #834: the opened codecs are not hardware or stopped working. Audio keeps running. */
    private fun checkVideoCodecs(key: String, call: Call) {
        if (call.state != Call.State.StreamsRunning) return
        val params = call.currentParams ?: return
        val direction = params.videoDirection
        if (!params.isVideoEnabled || direction == MediaDirection.Inactive) {
            videoRunningSinceMs.remove(key)
            return
        }
        val sends = direction != MediaDirection.RecvOnly
        val receives = direction != MediaDirection.SendOnly
        val used = params.usedVideoPayloadType?.mimeType.orEmpty()
        val now = SystemClock.elapsedRealtime()
        val since = videoRunningSinceMs.getOrPut(key) { now }
        if (videoCodecs.verdict(used, now - since, sends, receives) == HardwareVideoPolicy.Verdict.OK) return

        log(
            "Video codec $used unusable (decoder=${videoCodecs.describe(encoder = false)} " +
                "encoder=${videoCodecs.describe(encoder = true)}), going to audio only"
        )
        // Stop feeding the encoder now, whether or not the update can be sent.
        call.isCameraEnabled = false
        val update = core.createCallParams(call) ?: return
        // Issue #50: re-pin the mandatory mode on every renegotiation.
        requiredByKey[key]?.let { update.mediaEncryption = toLinphoneEncryption(it) }
        update.isVideoEnabled = false
        update.videoDirection = MediaDirection.Inactive
        val rc = call.update(update)
        if (rc != 0) {
            // The verdict stays, so the next check tries again.
            log("Video codec change could not be sent rc=$rc")
            return
        }
        // #1314: this in-dialog update transaction is open until settled.
        markOurCallUpdate(key)
        videoCodecs.forget()
        videoRunningSinceMs.remove(key)
        listener.onSipVideoUnavailable(key, VideoFailure.NO_HARDWARE_CODEC)
    }

    /** #834: tells the user once why a call with requested video runs on audio only. */
    private fun publishVideoNotice(key: String, call: Call) {
        val accepted = offeredVideoKeys.remove(key)
        val invited = invitedWithVideoKeys.remove(key)
        val videoOn = call.currentParams?.isVideoEnabled == true
        // We accepted video and the peer offered some, so the only way to end
        // up without is that the two sides had no codec in common.
        val noShared = accepted && call.remoteParams?.isVideoEnabled == true
        val failure = pendingVideoNotices.remove(key)
            ?: VideoFailure.NO_SHARED_CODEC.takeIf { noShared }
            // The peer may lack the codec or simply not want video.
            ?: VideoFailure.UPGRADE_REJECTED.takeIf { invited }
        if (failure != null && !videoOn) {
            log("Video unavailable: ${failure.name}")
            // Reverts the optimistic state of the app, which would otherwise
            // overwrite the notice (this can run inside acceptUpdate).
            if (accepted) listener.onSipVideoUpgradeRejected(key, "no shared video codec")
            listener.onSipVideoUnavailable(key, failure)
        }
    }

    private fun refuseVideo(key: String) {
        // The first event reverts the optimistic toggle, the second says why.
        listener.onSipVideoUpgradeRejected(key, "no hardware video codec")
        listener.onSipVideoUnavailable(key, VideoFailure.NO_HARDWARE_CODEC)
    }

    override fun setVideoEnabled(key: String, enabled: Boolean) {
        val call = calls[key] ?: return
        if (enabled && !refreshVideoCodecs()) {
            // A deferred request of the peer still needs its answer (#595).
            if (call.state == Call.State.UpdatedByRemote) respondToRemoteVideoUpgrade(key, accept = false)
            return refuseVideo(key)
        }
        runCatching {
            val params = core.createCallParams(call) ?: return
            // Issue #50: re-pin the mandatory mode on every renegotiation;
            // createCallParams must never silently drop protection.
            requiredByKey[key]?.let { params.mediaEncryption = toLinphoneEncryption(it) }
            val remoteHasVideo = call.remoteParams?.isVideoEnabled == true
            params.isVideoEnabled = enabled || remoteHasVideo
            params.videoDirection = when {
                enabled -> MediaDirection.SendRecv
                remoteHasVideo -> MediaDirection.RecvOnly
                else -> MediaDirection.Inactive
            }
            call.isCameraEnabled = enabled
            // Issue #595: a remote video re-INVITE is already in flight
            // (UpdatedByRemote, deferred in the state handler) with video
            // in the remote params but not yet in the current params.
            // A fresh update() collides with it and returns rc=-1, so
            // accept the pending update instead; StreamsRunning then
            // delivers the verdict via pendingVideoUpgradeKeys.
            val pendingRemoteVideoUpgrade = enabled &&
                call.state == Call.State.UpdatedByRemote &&
                remoteHasVideo &&
                call.currentParams?.isVideoEnabled != true
            var upgradeSent = false
            // A new toggle replaces any earlier attempt and its refusal.
            val remoteVideoAlreadyOn = receivesVideo(call)
            cancelVideoUpgradeWatch(key)
            refusedVideoPackets.remove(key)
            if (pendingRemoteVideoUpgrade) {
                val acceptRc = call.acceptUpdate(params)
                if (acceptRc == 0) {
                    cancelVideoPromptTimer(key)
                    pendingVideoUpgradeKeys += key
                    upgradeSent = true
                    log("Accepted pending remote video upgrade")
                    // #595: the no-picture check runs for every request.
                    watchVideoUpgrade(key, call)
                } else {
                    log("Video upgrade send failed rc=$acceptRc")
                    if (enabled && key in connectedKeys) {
                        listener.onSipVideoUpgradeRejected(key, "video upgrade could not be sent")
                    }
                }
            } else {
                val updateRc = call.update(params)
                if (updateRc == 0) {
                    // #1314: this in-dialog update transaction is open until settled.
                    markOurCallUpdate(key)
                }
                if (enabled && key in connectedKeys) {
                    if (updateRc == 0) {
                        pendingVideoUpgradeKeys += key
                        upgradeSent = true
                        // #595: the no-picture check runs for EVERY request,
                        // also when the remote params already say video (a PBX
                        // answers sendrecv before the person answers) and on a
                        // second request in the same call. The watch is
                        // idempotent per call: a new toggle cancels and re-arms.
                        watchVideoUpgrade(key, call)
                    } else {
                        log("Video upgrade send failed rc=$updateRc")
                        // #642: a failed send must not leave the camera
                        // flagged as enabled (no false Video ON state).
                        call.isCameraEnabled = false
                        listener.onSipVideoUpgradeRejected(key, "video upgrade could not be sent")
                    }
                } else if (updateRc == 0) {
                    upgradeSent = true
                }
                // Camera-off (disable) only claims success on an accepted update.
                if (!enabled && updateRc == 0) upgradeSent = true
            }
            if (!enabled) pendingVideoUpgradeKeys.remove(key) // #532: user cancelled the pending upgrade; no verdict owed
            emitEncryptionState(key, call, settled = true) // #50: verify no downgrade.
            // #595: never claim video is on after a failed send (rc=-1).
            if (upgradeSent) {
                log("Video ${if (enabled) "enabled" else "disabled"} (re-INVITE)")
            }
            emitVideoState(key, call, incomingVideoOffer = false)
        }.onFailure { err ->
            log("Video toggle error: ${err.javaClass.simpleName}")
        }
    }

    override fun respondToRemoteVideoUpgrade(key: String, accept: Boolean) {
        val call = calls[key] ?: return
        cancelVideoPromptTimer(key)
        if (accept && !refreshVideoCodecs()) {
            respondToRemoteVideoUpgrade(key, accept = false)
            return refuseVideo(key)
        }
        runCatching {
            val params = core.createCallParams(call) ?: return
            // Issue #50: re-pin the mandatory mode on renegotiation.
            requiredByKey[key]?.let { params.mediaEncryption = toLinphoneEncryption(it) }
            params.isVideoEnabled = accept
            params.videoDirection = if (accept) MediaDirection.SendRecv else MediaDirection.Inactive
            call.isCameraEnabled = accept
            // Before the call: Linphone can report StreamsRunning inside it.
            if (accept) offeredVideoKeys += key
            refusedVideoPackets.remove(key)
            val acceptRc = call.acceptUpdate(params)
            if (acceptRc != 0) offeredVideoKeys -= key
            emitEncryptionState(key, call, settled = true) // #50: verify no downgrade.
            if (acceptRc == 0) {
                log("Remote video upgrade ${if (accept) "accepted" else "declined"}")
                if (accept) {
                    // #595 B side: the accepting side watches for the peer's
                    // picture with a shorter grace; it has already been asked.
                    pendingVideoUpgradeKeys += key
                    watchVideoUpgrade(key, call, acceptSide = true)
                }
                emitVideoState(key, call, incomingVideoOffer = false)
            } else {
                log("Video upgrade ${if (accept) "accept" else "decline"} failed rc=$acceptRc")
                if (accept) {
                    listener.onSipVideoUpgradeRejected(key, "video upgrade could not be sent")
                }
                // Issue #750 Part B follow-up (G1): the refusal failed (rc!=0),
                // so the pending re-INVITE is unanswered - re-emit the offer
                // (re-offer) instead of clearing banner and offer over a request
                // nobody answered, so the UI banner / coordinator retry can
                // answer it. A failed accept already surfaced the rejection and
                // keeps the offer cleared.
                emitVideoState(key, call, incomingVideoOffer = acceptRc != 0 && !accept)
            }
        }.onFailure { err ->
            log("Video upgrade response error: ${err.javaClass.simpleName}")
        }
    }

    override fun switchCamera(): Boolean {
        val cameras = realCameraDevices()
        if (cameras.size < 2) return false
        val current = core.videoDevice
        val idx = cameras.indexOf(current)
        val next = cameras[(idx + 1) % cameras.size]
        return runCatching {
            core.videoDevice = next
            // #819/#825: the restarted camera needs its preview attached again.
            videoWindows.rebindPreview()
            log("Camera switched")
            true
        }.onFailure { err ->
            log("Camera switch error: ${err.javaClass.simpleName}")
        }.getOrDefault(false)
    }

    override fun canSwitchCamera(): Boolean = realCameraDevices().size >= 2

    override fun verifyZrtpSas(key: String, verified: Boolean) {
        val call = calls[key] ?: return
        runCatching {
            call.authenticationTokenVerified = verified
            log("ZRTP SAS ${if (verified) "verified" else "rejected"}")
            emitEncryptionState(key, call, call.authenticationToken, settled = true)
        }
    }

    private fun realCameraDevices(): List<String> =
        runCatching { core.videoDevicesList.toList() }
            .getOrDefault(emptyList())
            .filter { !it.contains("StaticImage", ignoreCase = true) }

    private fun selectPreferredFrontCamera() {
        val cameras = realCameraDevices()
        val front = cameras.firstOrNull {
            it.contains("front", ignoreCase = true) || it.contains("facing=1", ignoreCase = true)
        } ?: cameras.firstOrNull()
        if (front != null) {
            runCatching { core.videoDevice = front }
        }
    }

    private fun toLinphoneEncryption(enc: SipMediaEncryption): MediaEncryption = when (enc) {
        SipMediaEncryption.NONE -> MediaEncryption.None
        SipMediaEncryption.SRTP -> MediaEncryption.SRTP
        SipMediaEncryption.DTLS -> MediaEncryption.DTLS
        SipMediaEncryption.ZRTP -> MediaEncryption.ZRTP
    }

    private fun fromLinphoneEncryption(enc: MediaEncryption?): SipMediaEncryption = when (enc) {
        MediaEncryption.SRTP -> SipMediaEncryption.SRTP
        MediaEncryption.DTLS -> SipMediaEncryption.DTLS
        MediaEncryption.ZRTP -> SipMediaEncryption.ZRTP
        else -> SipMediaEncryption.NONE
    }

    /**
     * Issue #50: the encryption mode in the caller's SDP offer, or null when it
     * is unknown. liblinphone's remote params only report SRTP or None: None
     * can also be a DTLS or ZRTP offer, so it is conclusive only for a line
     * that requires SRTP. An INVITE without SDP has no audio stream here.
     */
    private fun offeredEncryption(call: Call, required: SipMediaEncryption?): SipMediaEncryption? {
        val offer = runCatching { call.remoteParams }.getOrNull() ?: return null
        if (!offer.isAudioEnabled) return null
        val offered = fromLinphoneEncryption(offer.mediaEncryption)
        return offered.takeIf { it != SipMediaEncryption.NONE || required == SipMediaEncryption.SRTP }
    }

    /**
     * Returns true only when the encryption state was Forwarded to the
     * listener as confirmed (#50): callers must not publish Connected (or
     * confirm a resume) on a Hold/Terminate observation.
     */
    private fun emitEncryptionState(
        key: String,
        call: Call,
        tokenOverride: String? = null,
        settled: Boolean = false,
    ): Boolean {
        if (key in endedKeys) return false
        val enc = fromLinphoneEncryption(call.currentParams?.mediaEncryption)
        val required = requiredByKey[key]
        val encName = enc.name
        val reqName = required?.name ?: SipMediaEncryption.NONE.name
        log("Media encryption enc=" + encName + " required=" + reqName)
        // Issue #46: at Connected the params can still report NONE before
        // negotiation settles (the callback can even arrive reentrantly
        // inside acceptWithParams), so an unsettled NONE holds instead of
        // terminating inline; EncryptionGuard semantics for settled
        // observations are unchanged (see EncryptionConfirmationPolicy).
        val nowMs = android.os.SystemClock.elapsedRealtime()
        when (
            EncryptionConfirmationPolicy.decide(
                required = required,
                negotiated = enc,
                settled = settled,
                firstMismatchAtMs = encryptionMismatchSinceByKey[key],
                nowMs = nowMs,
                graceMs = ENCRYPTION_SETTLE_GRACE_MS,
            )
        ) {
            EncryptionConfirmationPolicy.Decision.Hold -> {
                if (key !in encryptionMismatchSinceByKey) {
                    encryptionMismatchSinceByKey[key] = nowMs
                }
                // Connected-distinct-from-confirmed (#50): no protected
                // forward and no encryption-confirmed event while held.
                log("Media encryption unconfirmed enc=$encName required=$reqName (awaiting settled negotiation)")
                // Plain media is never shown as protected, not even for the
                // short wait before the call is ended.
                if (enc == SipMediaEncryption.NONE) {
                    listener.onCallEncryptionChanged(key, SipMediaEncryption.NONE, false, "")
                }
                scheduleEncryptionSettle(key, call)
                return false
            }
            EncryptionConfirmationPolicy.Decision.Terminate -> {
                val endText = if (enc == SipMediaEncryption.NONE) {
                    "unencrypted media rejected"
                } else {
                    "unexpected media encryption"
                }
                // Local policy termination: there is no SIP response, so this
                // log is the only place the "why" is recorded before the
                // deferred finishCall publishes the generic end reason (#1212).
                log("Media encryption terminating enc=$encName required=$reqName endText=$endText")
                cancelEncryptionHold(key)
                // Never terminate inline inside a core callback: on
                // VM136 the Connected callback ran reentrantly inside
                // acceptWithParams (Call/Core locks held) and the inline
                // terminate() aborted liblinphone (SIGABRT, deterministic
                // x2). Defer off the callback via the main handler (the
                // recovery/Bluetooth-retry defer pattern in this file) so
                // accept returns to the looper first; endedKeys in
                // finishCall keeps this strictly once.
                //
                // PR #284 HOLD race: the posted runnable is tracked per
                // key so a Forward that settles before it runs cancels
                // it (removeCallbacks + holder token in
                // cancelEncryptionHold, also reached from finishCall and
                // shutdown), and it re-decides with fresh params at
                // execution: a now-matching / not-required negotiation
                // suppresses the hangup instead of ending a protected
                // call. The endedKeys/identity guard stays in the action.
                val termination = DeferredEncryptionTermination(
                    requiredNow = { requiredByKey[key] },
                    negotiatedNow = { fromLinphoneEncryption(call.currentParams?.mediaEncryption) },
                    action = {
                        if (!closedFlag && key !in endedKeys && calls[key] === call) {
                            finishCall(key, endText)
                            hangup(key)
                        }
                    },
                )
                encryptionTerminateRunnables[key] = termination
                mainHandler.post(termination)
                return false
            }
            EncryptionConfirmationPolicy.Decision.Forward -> cancelEncryptionHold(key)
        }
        if (relayRequiredByKey.contains(key)) {
            val iceStateName = runCatching { call.audioStats?.iceState?.name }.getOrNull()
            val nowMs = android.os.SystemClock.elapsedRealtime()
            when (
                RelayTerminationPolicy.decide(
                    relayRequired = true,
                    iceStateName = iceStateName,
                    firstNonRelayAtMs = relayFirstNonRelayAtMsByKey[key],
                    nowMs = nowMs
                )
            ) {
                RelayTerminationPolicy.Decision.Forward -> {
                    relayFirstNonRelayAtMsByKey.remove(key)
                }
                RelayTerminationPolicy.Decision.StartGrace -> {
                    if (!relayFirstNonRelayAtMsByKey.containsKey(key)) {
                        relayFirstNonRelayAtMsByKey[key] = nowMs
                    }
                }
                RelayTerminationPolicy.Decision.Terminate -> {
                    relayFirstNonRelayAtMsByKey.remove(key)
                    log("Media relay not established")
                    finishCall(key, "Media relay not established")
                    hangup(key)
                    return false
                }
            }
        }
        val sas = (tokenOverride ?: call.authenticationToken).orEmpty()
        val verified = when (enc) {
            SipMediaEncryption.ZRTP -> runCatching { call.authenticationTokenVerified }.getOrDefault(false)
            SipMediaEncryption.SRTP, SipMediaEncryption.DTLS -> true
            SipMediaEncryption.NONE -> false
        }
        listener.onCallEncryptionChanged(key, enc, verified, sas)
        return true
    }

    /**
     * #50 early media: report the negotiated media encryption while the call
     * still rings and far-end media already flows (OutgoingEarlyMedia /
     * IncomingEarlyMedia), with the same [enc] derivation as the Connected path
     * ([emitEncryptionState]). Report-only: the mandatory-encryption settle
     * policy stays at Connected/StreamsRunning, so ringing is never hung up
     * early; the publication is what turns CHECKING into the early-media
     * outcome (plain -> red banner, protected -> nothing).
     * #1566: the streams start after this state change, so a plain reading is
     * read again before it is reported ([EarlyMediaEncryptionCheck]). From the
     * answer on [emitEncryptionState] is the only reporter.
     */
    private fun reportEarlyMediaEncryption(key: String, call: Call) {
        val read = {
            if (closedFlag || key in endedKeys || key in q850AnsweredKeys || calls[key] !== call) null
            else fromLinphoneEncryption(call.currentParams?.mediaEncryption)
        }
        earlyMediaEncryption.start(key, read) { enc ->
            val sas = runCatching { call.authenticationToken }.getOrNull().orEmpty()
            val verified = when (enc) {
                SipMediaEncryption.ZRTP -> runCatching { call.authenticationTokenVerified }.getOrDefault(false)
                SipMediaEncryption.SRTP, SipMediaEncryption.DTLS -> true
                SipMediaEncryption.NONE -> false
            }
            log("Early media encryption enc=" + enc.name)
            listener.onCallEncryptionChanged(key, enc, verified, sas)
        }
    }

    /** Codec badge for the first-connect event (#50; shared by Connected and settle paths). */
    private fun connectedBadge(call: Call): String {
        val audioCodec = call.currentParams?.usedAudioPayloadType?.mimeType ?: "SIP"
        val videoCodec = call.currentParams?.usedVideoPayloadType?.mimeType
        return if (call.currentParams?.isVideoEnabled == true && !videoCodec.isNullOrBlank()) {
            "$audioCodec / $videoCodec"
        } else {
            audioCodec
        }
    }

    // Bounded settle re-check (RelayTerminationPolicy discipline): if no
    // StreamsRunning/onCallEncryptionChanged observation settles the hold
    // first, re-read the params once the grace window has elapsed and let
    // the settled decision terminate (once, deferred) on a sustained NONE.
    private fun scheduleEncryptionSettle(key: String, call: Call) {
        if (encryptionSettleRunnables.containsKey(key)) return
        val firstMismatchAtMs = encryptionMismatchSinceByKey[key] ?: return
        val elapsedMs = android.os.SystemClock.elapsedRealtime() - firstMismatchAtMs
        val task = Runnable {
            encryptionSettleRunnables.remove(key)
            if (closedFlag || key in endedKeys || calls[key] !== call) return@Runnable
            // Issue #50 (checker): a Forward that arrives ONLY via this
            // settle timer must still fire first-connect — the Connected
            // observation was held, so no StreamsRunning may ever follow.
            val forwarded = emitEncryptionState(key, call, settled = true)
            // #1102: answered marking independent of the Forward verdict.
            q850AnsweredKeys.add(key)
            if (forwarded && connectedKeys.add(key)) {
                val badge = connectedBadge(call)
                log("SIP connected ($badge)")
                listener.onCallConnected(key, badge)
            }
        }
        encryptionSettleRunnables[key] = task
        mainHandler.postDelayed(task, (ENCRYPTION_SETTLE_GRACE_MS - elapsedMs).coerceAtLeast(0L))
    }

    private fun cancelEncryptionHold(key: String) {
        encryptionMismatchSinceByKey.remove(key)
        encryptionSettleRunnables.remove(key)?.let { mainHandler.removeCallbacks(it) }
        // PR #284 HOLD: also cancel any posted deferred termination, so
        // a Forward settle after posting cannot be hung up by it. The
        // holder token covers a runnable already dequeued by the handler.
        encryptionTerminateRunnables.remove(key)?.let {
            it.cancel()
            mainHandler.removeCallbacks(it)
        }
    }

    private fun emitVideoState(key: String, call: Call, incomingVideoOffer: Boolean) {
        val currentParams = call.currentParams
        val videoEnabled = currentParams?.isVideoEnabled == true
        val dir = currentParams?.videoDirection
        val localActive = videoEnabled &&
            (dir == MediaDirection.SendRecv || dir == MediaDirection.SendOnly) &&
            runCatching { call.isCameraEnabled }.getOrDefault(true)
        val refusedAt = refusedVideoPackets[key]
        val refused = refusedAt != null && videoPacketsReceived(call) <= refusedAt
        val remoteActive = videoEnabled && !refused &&
            (dir == MediaDirection.SendRecv || dir == MediaDirection.RecvOnly)
        // Issue #642: derive the codec chip from the settled params at this
        // transition (connectedBadge), so a mid-call video upgrade updates
        // the badge instead of keeping the initial audio-only snapshot.
        val codecBadge = connectedBadge(call).let { if (refused) it.substringBefore(" / ") else it }
        listener.onCallVideoStateChanged(
            callKey = key,
            localVideoEnabled = localActive,
            remoteVideoEnabled = remoteActive,
            incomingVideoOffer = incomingVideoOffer,
            canSwitchCamera = canSwitchCamera(),
            codecName = codecBadge
        )
    }

    private fun receivesVideo(call: Call): Boolean {
        val params = call.currentParams ?: return false
        return params.isVideoEnabled &&
            (params.videoDirection == MediaDirection.SendRecv || params.videoDirection == MediaDirection.RecvOnly)
    }

    private fun videoPacketsReceived(call: Call): Long =
        runCatching { call.videoStats?.rtpPacketRecv?.toLong() ?: 0L }.getOrDefault(0L)

    /** #595 B side: the video prompt expires on its own; nobody has to tap. */
    private fun armVideoPromptExpiry(key: String) {
        cancelVideoPromptTimer(key)
        val task = Runnable {
            videoPromptTimers.remove(key)
            val call = calls[key] ?: return@Runnable
            if (key in endedKeys || closedFlag) return@Runnable
            log("sip_video_prompt_expired")
            respondToRemoteVideoUpgrade(key, accept = false)
        }
        videoPromptTimers[key] = task
        mainHandler.postDelayed(task, 25_000)
    }

    private fun cancelVideoPromptTimer(key: String) {
        videoPromptTimers.remove(key)?.let { mainHandler.removeCallbacks(it) }
    }

    /**
     * #595 B side: accepting-side watch with the shorter grace (~10 s); the
     * accepting side has already been asked, nobody still has to answer.
     */
    private fun watchVideoUpgrade(key: String, call: Call, acceptSide: Boolean = false) {
        val watch = if (acceptSide) videoUpgradeWatchAccept else videoUpgradeWatch
        val runnables =
            if (acceptSide) videoUpgradeWatchAcceptRunnables else videoUpgradeWatchRunnables
        watch.start(key, videoPacketsReceived(call))
        // #595 check finding: a repeated watch for the same key must not leak
        // the previous runnable (map entry is overwritten, the old one would
        // keep ticking a restarted attempt).
        runnables.remove(key)?.let { mainHandler.removeCallbacks(it) }
        var waitedTicks = 0
        val task = object : Runnable {
            override fun run() {
                if (closedFlag || key in endedKeys || calls[key] !== call) return
                val verdict = watch.tick(
                    key,
                    videoPacketsReceived(call),
                    running = call.state == Call.State.StreamsRunning
                )
                when (verdict) {
                    LinphoneVideoUpgradeWatch.Verdict.WAIT -> {
                        // Asked again each tick: a request made before the
                        // video stream exists is not remembered by it.
                        runCatching { call.requestNotifyNextVideoFrameDecoded() }
                        if (!acceptSide) {
                            // #595: show that we are still waiting for the peer's
                            // video (a person may be answering). Fixed text plus the
                            // seconds waited; never the call key (private).
                            waitedTicks++
                            log("sip_video_upgrade_waiting waited_s=${waitedTicks}")
                        }
                        mainHandler.postDelayed(this, LinphoneVideoUpgradeWatch.TICK_MS)
                    }
                    LinphoneVideoUpgradeWatch.Verdict.LANDED -> {
                        cancelVideoUpgradeWatch(key)
                        pendingVideoUpgradeKeys.remove(key)
                    }
                    LinphoneVideoUpgradeWatch.Verdict.FAILED -> {
                        cancelVideoUpgradeWatch(key)
                        if (pendingVideoUpgradeKeys.remove(key)) {
                            // Issue #532: reuse endReasonText(call, ...) exactly
                            // like the settled StreamsRunning verdict below, so a
                            // 488-class rejection carries code+phrase when
                            // errorInfo has them; the generic fallback stays when
                            // it does not. No other watch semantics change.
                            // #595: the phone server may already have answered
                            // this request with video on before the person
                            // answered; take the video offer back so a late
                            // accepter is not left on a black screen.
                            takeVideoOfferBack(key, call)
                            refuseVideoUpgrade(key, call, endReasonText(call, "video upgrade rejected"))
                        }
                    }
                    LinphoneVideoUpgradeWatch.Verdict.NONE -> Unit
                }
            }
        }
        runnables[key] = task
        mainHandler.postDelayed(task, LinphoneVideoUpgradeWatch.TICK_MS)
    }

    private fun cancelVideoUpgradeWatch(key: String) {
        videoUpgradeWatch.cancel(key)
        videoUpgradeWatchRunnables.remove(key)?.let { mainHandler.removeCallbacks(it) }
        // #595 B side: the accepting-side watch shares the call key.
        videoUpgradeWatchAccept.cancel(key)
        videoUpgradeWatchAcceptRunnables.remove(key)?.let { mainHandler.removeCallbacks(it) }
    }

    /**
     * #595: the request was answered with video but no picture came. Send an
     * update without video, so the other side does not sit on a black screen
     * when it accepts late. Silent when the call cannot update.
     */
    private fun takeVideoOfferBack(key: String, call: Call) {
        // #595 review guard: an answer is already in flight; let it settle
        // instead of colliding with it (call.update() during UpdatedByRemote
        // returns rc=-1, the #595 collision).
        if (call.state == Call.State.UpdatedByRemote) {
            log("Video offer take-back skipped: answer pending (UpdatedByRemote)")
            return
        }
        runCatching {
            val params = core.createCallParams(call) ?: return@runCatching
            requiredByKey[key]?.let { params.mediaEncryption = toLinphoneEncryption(it) }
            params.isVideoEnabled = false
            params.videoDirection = MediaDirection.Inactive
            call.isCameraEnabled = false
            val rc = call.update(params)
            log(if (rc == 0) "Video offer taken back" else "Video offer take-back failed rc=$rc")
        }
    }

    /** A refused upgrade: camera off, video state off, then exactly one notice. */
    private fun refuseVideoUpgrade(key: String, call: Call, reason: String) {
        runCatching { call.isCameraEnabled = false }
        refusedVideoPackets[key] = videoPacketsReceived(call)
        log("Video upgrade rejected")
        emitVideoState(key, call, incomingVideoOffer = false)
        listener.onSipVideoUpgradeRejected(key, reason)
    }

    /**
     * Media item (b): camera/display failures are CallListener callbacks,
     * not CoreListener ones. One stub per tracked call; all other callbacks
     * keep their interface defaults. Events are identity- and tombstone-
     * guarded exactly like the core listener, then forwarded on the same
     * (main) thread as every other engine callback.
     */
    private fun attachCallListener(key: String, call: Call) {
        if (callListeners.containsKey(key)) return
        val callListener = object : CallListenerStub() {
            override fun onNextVideoFrameDecoded(call: Call) {
                if (closedFlag || key in endedKeys || calls[key] !== call) return
                videoFrameSeenKeys.add(key)
                videoUpgradeWatch.onFrameDecoded(key)
                onVideoFrameProbed(key)
            }

            override fun onCameraNotWorking(call: Call, cameraName: String) {
                if (closedFlag || key in endedKeys || calls[key] !== call) return
                log("Video camera not working")
                listener.onSipCameraNotWorking(key)
            }

            override fun onVideoDisplayErrorOccurred(call: Call, errorCode: Int) {
                if (closedFlag || key in endedKeys || calls[key] !== call) return
                log("Video display error")
                listener.onSipVideoDisplayError(key)
            }
        }
        // Tracked before registering so a synchronous callback is never left
        // with an untracked listener; a failed registration drops it again.
        callListeners[key] = callListener
        if (runCatching { call.addListener(callListener) }.isFailure) {
            callListeners.remove(key)
        }
    }

    private fun detachCallListener(key: String) {
        val callListener = callListeners.remove(key) ?: return
        calls[key]?.let { call -> runCatching { call.removeListener(callListener) } }
    }

    override fun decline(key: String, busy: Boolean): Boolean {
        val call = calls[key] ?: return false
        return runCatching { call.decline(if (busy) Reason.Busy else Reason.Declined) == 0 }.getOrDefault(false)
    }

    override fun hangup(key: String): Boolean {
        val call = calls[key] ?: return false
        val accepted = runCatching { call.terminate() == 0 }.getOrDefault(false)
        if (accepted) cancelBluetoothRetry(key)
        return accepted
    }

    override fun reconcileEnd(key: String): Boolean {
        val call = calls[key] ?: return false
        if (key in endedKeys) return false
        val state = runCatching { call.state }.getOrNull() ?: return false
        if (calls[key] !== call || key in endedKeys) return false
        return when (state) {
            Call.State.Error, Call.State.End, Call.State.Released -> {
                finishCall(key, "Call ended")
                // #1314: a reconciled end still applies a postponed removal or
                // rebuild if the terminal callback did not - the app's reconcile
                // path must not strand a line past its cleanup either.
                if (pendingRemovals.isNotEmpty() || pendingRebuilds.isNotEmpty()) {
                    mainHandler.post {
                        drainPendingRebuilds()
                        drainRemovals()
                    }
                }
                if (state == Call.State.Released && calls.remove(key, call)) {
                    endedKeys.remove(key)
                    callAccountByKey.remove(key)
                }
                false
            }
            Call.State.IncomingReceived, Call.State.IncomingEarlyMedia,
            Call.State.Connected, Call.State.StreamsRunning, Call.State.Paused, Call.State.PausedByRemote,
            Call.State.OutgoingRinging, Call.State.OutgoingEarlyMedia, Call.State.OutgoingProgress ->
                runCatching { core.calls.any { it === call } }.getOrDefault(false) &&
                    calls[key] === call && key !in endedKeys
            else -> false
        }
    }

    override fun hasCall(key: String): Boolean = calls.containsKey(key)

    // #1330 marker: the contract query reads the storage pushed by the coordinator.
    override fun owesHangup(key: String): Boolean = key in owedHangupKeys

    override fun noteOwedHangup(key: String, owed: Boolean) {
        if (owed) owedHangupKeys.add(key) else owedHangupKeys.remove(key)
    }

    /**
     * Issue #55 live gate: the call must still exist in the engine, still be
     * a pinned incoming call, not be in the ended tombstone, and still be in
     * an incoming state. `calls.containsKey` alone is true for a declined
     * call until `Released`, which is exactly the stale window #55 closes.
     */
    override fun isLiveIncomingCall(key: String): Boolean {
        if (closedFlag || key in endedKeys || key !in incomingPins) return false
        val call = calls[key] ?: return false
        val st = runCatching { call.state }.getOrNull() ?: return false
        return st == Call.State.IncomingReceived || st == Call.State.IncomingEarlyMedia
    }

    override fun getCallStats(key: String): SipCallStatsSnapshot? {
        val call = calls[key] ?: return null
        return runCatching {
            val audio = call.audioStats
            val params = call.currentParams
            val videoEnabled = params?.isVideoEnabled == true
            val audioPt = params?.usedAudioPayloadType
            val videoPt = if (videoEnabled) params.usedVideoPayloadType else null
            // Issue #489: the pinned SDK exposes per-stream stats; video is read
            // only while video is negotiated so a stale/empty stream never adds noise.
            val video = if (videoEnabled) runCatching { call.videoStats }.getOrNull() else null
            // Camera facts are Core-level, not part of CallStats (javap 5.4.129:
            // Core.getVideoDevice / Core.getCurrentPreviewVideoDefinition).
            // Each read is isolated: an SDK throw must not discard the whole snapshot.
            val cameraDevice = if (videoEnabled) runCatching { core.videoDevice }.getOrNull() else null
            val previewSize = if (videoEnabled) {
                runCatching { core.currentPreviewVideoDefinition }.getOrNull()
                    ?.let { LinphoneStatsMapping.previewSize(it.width, it.height) }
            } else {
                null
            }
            // #831 G1 uplink debug figure: javap-verified 5.4.129 APIs
            // (Core.isMicEnabled, Call.getMicrophoneMuted). Each read is
            // isolated so an SDK throw leaves that flag null, not the snapshot.
            val micEnabled = runCatching { core.isMicEnabled }.getOrNull()
            val microphoneMuted = runCatching { call.microphoneMuted }.getOrNull()
            val enc = fromLinphoneEncryption(params?.mediaEncryption)
            val srtpSuite = audio?.srtpSuite?.name.orEmpty()
            val encText = when {
                enc == SipMediaEncryption.NONE -> "None"
                srtpSuite.isNotBlank() && !srtpSuite.equals("Invalid", ignoreCase = true) ->
                    "${enc.shortLabel} ($srtpSuite)"
                else -> enc.shortLabel
            }
            val jitterMs = audio?.let {
                if (it.jitterBufferSizeMs > 0f) it.jitterBufferSizeMs
                else it.receiverInterarrivalJitter * 1000f
            } ?: 0f
            val rttMs = ((audio?.roundTripDelay ?: 0f) * 1000f).coerceAtLeast(0f)
            // #819: far-end RTCP report block age for the audio stream, observed before
            // the snapshot is built so a throw below cannot skip the observation.
            // Null audio stats observe nothing: a zeros tuple here would stamp
            // a false fresh on the transient-null poll (checker residual).
            val farAudioAgeMs = audio?.let {
                farReportAge.observe(
                    "$key/audio",
                    tuple = listOf(it.receiverLossRate, it.receiverInterarrivalJitter),
                )
            }
            SipCallStatsSnapshot(
                remotePeer = runCatching { call.remoteAddress?.asStringUriOnly() }.getOrNull().orEmpty(),
                sipCallId = runCatching { call.callLog?.callId }.getOrNull().orEmpty(),
                audioCodec = audioPt?.mimeType.orEmpty().ifBlank { "—" },
                audioSampleRateHz = audioPt?.clockRate ?: 0,
                videoCodec = videoPt?.mimeType.orEmpty(),
                encryption = encText,
                downloadKbps = (audio?.downloadBandwidth ?: 0f).coerceAtLeast(0f),
                uploadKbps = (audio?.uploadBandwidth ?: 0f).coerceAtLeast(0f),
                packetsRecv = (audio?.rtpPacketRecv ?: 0).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                packetsSent = (audio?.rtpPacketSent ?: 0).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                bytesRecv = (audio?.rtpRecv ?: 0).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                bytesSent = (audio?.rtpSent ?: 0).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                lossRateRxPercent = (audio?.localLossRate ?: 0f).coerceAtLeast(0f),
                // What the far end reports back; senderLossRate is our own receive loss.
                lossRateTxPercent = (audio?.receiverLossRate ?: 0f).coerceAtLeast(0f),
                discardedPackets = (audio?.rtpDiscarded ?: 0).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                jitterMs = jitterMs.coerceAtLeast(0f),
                roundTripMs = rttMs,
                // #754: RTCP RX bandwidth (oRTP 1 s sliding window) is the
                // only RTCP-received evidence the SDK exposes; the media
                // inactivity policy reads it as "RTCP arrived recently".
                rtcpDownloadKbps = (audio?.rtcpDownloadBandwidth ?: 0f).coerceAtLeast(0f),
                iceState = audio?.iceState?.name ?: "unknown",
                // Issue #489 extensions. Only javap-verified 5.4.129 sources are
                // read; everything the pinned SDK does not expose stays null.
                videoDirection = LinphoneStatsMapping.directionToken(params?.videoDirection?.name),
                bitrateKbps = LinphoneStatsMapping.aggregateBitrateKbps(
                    audioDownloadKbps = audio?.downloadBandwidth,
                    audioUploadKbps = audio?.uploadBandwidth,
                    videoDownloadKbps = video?.downloadBandwidth,
                    videoUploadKbps = video?.uploadBandwidth,
                ),
                packetLoss = LinphoneStatsMapping.cumulativePacketLoss(
                    audio = audio?.rtpCumPacketLoss,
                    video = video?.rtpCumPacketLoss,
                ),
                cameraFacing = LinphoneStatsMapping.cameraFacing(cameraDevice),
                cameraWidth = previewSize?.first,
                cameraHeight = previewSize?.second,
                // #831 G1 mic flags (pinned 5.4.129; null on SDK throw).
                micEnabled = micEnabled,
                microphoneMuted = microphoneMuted,
                engineRating = LinphoneStatsMapping.rating(runCatching { call.currentQuality }.getOrNull()),
                lateRatePercent = audio?.localLateRate?.coerceAtLeast(0f),
                micSilenced = micSilencedByAndroid(),
                soundPacketsSent = LinphoneStatsMapping.soundPacketsSent { audio?.rtpPacketSent?.toLong() },
                videoStream = video?.let { runCatching { videoStreamStats(key, call, it) }.getOrNull() },
                farReportAgeMs = farAudioAgeMs,
            )
        }.getOrNull()
    }

    // Keys for which mute was deliberately requested while they were live.
    // Prevents answer() from discarding a pre-answer mute for the same call,
    // while still allowing reset for a genuinely new call after a muted one ended.
    private val muteRequestedForKeys = HashSet<String>()

    /**
     * `core.setMicEnabled` is core-wide and outlives the call it was set for,
     * while the app starts every call unmuted. Without this, the call after a
     * muted one sends silence although the screen says unmuted (#845).
     * Skipped while another call exists, so its mute is never undone.
     */
    private fun resetMicForNewCall(key: String) {
        val liveKeys = calls.keys.filterNot { it in endedKeys }.toSet()
        if (!shouldResetMicForNewCall(key, liveKeys, core.isMicEnabled, muteRequestedForKeys)) return
        log("mic re-enabled for a new call")
        // Engine-initiated, not a user unmute: do not let it release
        // playback holds (the outgoing hold is armed before INVITE bind,
        // which is where this reset runs).
        internalMuteReset = true
        try {
            setMute(false)
        } finally {
            internalMuteReset = false
        }
    }

    override fun setMute(muted: Boolean) {
        // #831: a user's unmute wins over the outgoing playback hold at
        // once (the user is present and wants sound; the mic path below
        // is untouched by the hold either way). The engine's own
        // stale-mute reset drives setMute(false) under internalMuteReset
        // and must not count as a user unmute.
        if (!muted && !internalMuteReset) releaseAllPlaybackHolds("unmute")
        if (muted) {
            muteRequestedForKeys.clear()
            muteRequestedForKeys.addAll(calls.keys.filterNot { it in endedKeys })
        } else {
            muteRequestedForKeys.clear()
        }
        core.setMicEnabled(!muted)
        // #834 defence in depth: the NEAR tap copies nothing while muted
        // (the app-side queue gates again before its ring).
        tapBridge?.setNearMuted(muted)
    }

    /**
     * #1564, #1221: the SDK opens the recorder only when it builds the sound stream. Neither a
     * device change nor `audioRouteChanged()` builds a new one (measured on the S25), a hold does.
     * So: hold, and resume when the core reports Paused (see [LinphoneMicReopen]).
     *
     * RFC 3264 section 8.4: "If the stream to be placed on hold was previously a sendrecv media
     * stream, it is placed on hold by marking it as sendonly." The other side hears nothing for
     * these two re-INVITEs; it could not hear us before them either.
     */
    override fun reopenMicCapture(key: String): MicReopenResult {
        if (closedFlag) return MicReopenResult.Refused(MicReopenRefusal.ENGINE_CLOSED)
        if (key in endedKeys) return MicReopenResult.Refused(MicReopenRefusal.CALL_ENDED)
        val call = calls[key] ?: return MicReopenResult.Refused(MicReopenRefusal.UNKNOWN_CALL)
        val state = runCatching { call.state }.getOrNull()
            ?: return MicReopenResult.Refused(MicReopenRefusal.SDK_ERROR)
        if (micReopen.isRunning(key)) return MicReopenResult.Invoked
        // In every other state the next stream start opens the microphone anyway.
        if (state != Call.State.StreamsRunning || labAudioKey != null) return MicReopenResult.Invoked
        micReopen.start(key)
        if (runCatching { call.pause() }.getOrDefault(-1) != 0) {
            micReopen.finish(key)
            log("Microphone reopen failed: hold refused")
            return MicReopenResult.Refused(MicReopenRefusal.SDK_ERROR)
        }
        localPauseMarker.onHoldAccepted(key) // no DTMF into the gap (#58)
        log("Microphone reopen: sound stream restarts")
        return MicReopenResult.Invoked
    }

    /** @return false when the core refused; the call is then still on our hold. */
    private fun resumeAfterMicReopen(key: String): Boolean {
        val call = calls[key] ?: return true
        if (runCatching { call.state }.getOrNull() != Call.State.Paused) return true
        return (runCatching { call.resume() }.getOrDefault(-1) == 0)
            .also { if (!it) log("Microphone reopen: resume refused") }
    }

    /** The hold stays on: show it, so that Resume is there for the user. */
    private fun showStuckMicReopenHold(key: String) {
        if (key !in calls || key in endedKeys) return
        log("Microphone reopen: call stays on hold")
        listener.onSipHoldNotEnded(key)

    }

    override fun canHold(): Boolean = !closedFlag // #57 capability pre-gate.

    override fun setHold(key: String, hold: Boolean): Boolean {
        val call = calls[key] ?: return false
        // #1564: our own short hold is under way. It becomes the user's; a second pause() would fail.
        if (hold && micReopen.isRunning(key)) {
            val state = runCatching { call.state }.getOrNull()
            if (state == Call.State.Pausing || state == Call.State.Paused) {
                micReopen.finish(key)
                if (state == Call.State.Paused) {
                    mainHandler.post { if (calls[key] === call) listener.onSipLocalHoldChanged(key, true) }
                }
                return true
            }
        }
        val result = runCatching { if (hold) call.pause() == 0 else call.resume() == 0 }
        val accepted = result.getOrDefault(false)
        if (!accepted) {
            val err = result.exceptionOrNull()
            log(if (err != null) "Hold failed: ${err.javaClass.simpleName}" else "Hold failed")
        }
        val confirmed = accepted && calls[key] === call
        if (confirmed) {
            if (hold) micReopen.finish(key) // the user's hold, never resumed by us (#1564)
            // Synchronous local-pause marker on engine acceptance (#58 residual):
            // between pause() == 0 and the core's Paused callback the SDK would
            // still return 0 from sendDtmf while transmitting nothing, so the
            // DTMF guard must see the hold immediately (mirrors Baresip).
            // Resume acceptance deliberately does NOT clear the marker: it
            // clears only at StreamsRunning, which emits the confirmation
            // callback (issue #57 step6 defect — see LinphoneLocalPauseMarker).
            if (hold) localPauseMarker.onHoldAccepted(key) else localPauseMarker.onResumeAccepted(key)
        }
        return confirmed
    }

    override fun canUseVideo(): Boolean = videoCodecs.offer().isNotEmpty()

    /**
     * Issue #60 S2 recording staging: on-device recording is unverified,
     * so this engine must not advertise recording support. Return true only
     * when recording support is verified and the engine can confirm recording
     * state; a future indicator must key off that state, never a tap.
     */
    override fun canRecordCall(): Boolean = false

    override fun startRecording(key: String, path: String): Boolean {
        // 1.2.0 no-record-capability (REC-OFF27-BLOCKER4): refuse before any
        // SDK call — no createCallParams, no recordFile re-INVITE, no settle,
        // no SDK start call. Recording never starts through this engine.
        log("Recording start refused: no record capability")
        return false
    }

    override fun stopRecording(key: String): Boolean {
        val call = calls[key] ?: return false
        val result = runCatching {
            if (call.isRecording) call.stopRecording()
            !call.isRecording
        }
        val stopped = result.getOrDefault(false)
        if (!stopped) {
            val err = result.exceptionOrNull()
            log(if (err != null) "Recording stop failed: ${err.javaClass.simpleName}" else "Recording stop failed")
        }
        return stopped
    }

    /**
     * Issue #4: after the recording re-INVITE, wait bounded for the call to
     * settle back in StreamsRunning before the SDK start call attaches the
     * recorder to live streams. Already settled exits immediately; a call that
     * ends or never settles fails closed (honest false).
     */
    private fun settleStreamsRunning(call: Call): Boolean {
        val deadline = SystemClock.elapsedRealtime() + RECORDING_SETTLE_MAX_MS
        while (true) {
            val state = runCatching { call.state }.getOrNull()
            if (state == Call.State.StreamsRunning) return true
            if (state == null || state.isTerminal()) return false
            if (SystemClock.elapsedRealtime() >= deadline) return false
            Thread.sleep(RECORDING_SETTLE_POLL_MS)
        }
    }

    // ---------------------------------------------------------------- Lab file audio (#845)

    /**
     * #845 debug-lab only: swaps the microphone and the speaker for the SDK's
     * own file filters on this call.
     *
     * Evidence on the pinned 5.4.129 SDK (javap of the cached AAR classes):
     * `Core.setUseFiles(boolean)`, `Core.setPlayFile(String)`,
     * `Core.setRecordFile(String)`. In liblinphone 5.4.129
     * (`linphonecore.c` / `audio-stream.cpp`) `use_files` forces
     * `captcard = playcard = nullptr` and starts the audio stream with
     * `io.input = MSResourceFile(play_file)` and
     * `io.output = MSResourceFile(record_file)`; mediastreamer wires
     * `MSFilePlayer` as the sending-graph source and `MSFileRec` at the end of
     * the receiving graph, so the source really is our uplink and the record
     * really is downlink-only (not the mixed call recorder used by
     * [startRecording]). Both filters are present in the shipped
     * libmediastreamer2.so.
     *
     * Refuses unless this is a DEBUG build, [accountId] was configured over
     * adb, and the call is an OUTGOING call to the PBX echo test
     * ([LabAudioGate.callRefusal]): incoming calls and every other number
     * keep the normal soundcard path. 1.2.0 no-record-capability
     * (REC-OFF27-BLOCKER4): the RECORD_FILE step refuses, so the far end is
     * never written even when a record path was configured; with none the
     * output file is null, so the local side still hears nothing.
     * [labAudioSteps] splits the apply into steps, and the refused RECORD_FILE
     * step would have handed the record file to the SDK only at StreamsRunning,
     * when the stream's `soundwrite` filter exists. In this mode the SDK has no soundcard at all:
     * `linphone_core_set_use_files` clears the ring/play/capture/media cards
     * (`linphonecore.c:7506`, 5.4.129), `audio-stream.cpp:495-496` forces
     * `captcard = playcard = nullptr`, the output resource is
     * `MSResourceFile` (`audio-stream.cpp:557-558`), `Call`/`Core` device
     * setters are no-ops (`call.cpp:1420-1435`, `core.cpp:1571-1590`) and the
     * ring stream gets a null card (`tone-manager.cpp:109`). No speaker,
     * headset or Bluetooth route is possible while a lab call is active.
     */
    private fun labAudioBegin(
        key: String,
        accountId: String,
        incoming: Boolean,
        targetUser: String?,
    ): Boolean {
        if (!BuildConfig.DEBUG) return false
        // No adb session for this account: an ordinary call, nothing to refuse.
        val config = LabAudioRegistry.configFor(accountId) ?: return false
        // Booleans instead of identifiers: SIP diagnostics must not carry
        // account ids or dialed strings (scripts/test_private_diagnostics.py).
        val isEchoTarget = LabAudioGate.callRefusal(incoming = false, targetUser = targetUser) == null
        LabAudioGate.callRefusal(incoming, targetUser)?.let { refusal ->
            log("lab_audio_refused reason=${refusal.name.lowercase()} echo=$isEchoTarget")
            return false
        }
        if (labAudioKey != null) {
            log("lab_audio_refused reason=busy")
            return false
        }
        val applied = runCatching {
            applyLabAudioSteps(LabAudioStage.CALL_CREATED, config)
            true
        }.getOrElse { error ->
            log("lab_audio_src apply failed: ${error.javaClass.simpleName}")
            runCatching { core.setRecordFile(null) }
            runCatching { core.setPlayFile(null) }
            runCatching { core.setUseFiles(false) }
            false
        }
        if (!applied) return false
        labAudioKey = key
        labAudioAccount = accountId
        labAudioConfig = config
        LabAudioRegistry.markActive(config)
        log(
            "lab_audio_src echo=$isEchoTarget file=${config.sourcePath} " +
                "record=${config.recordPath ?: "-"} loop=${config.loop} active=true"
        )
        scheduleLabAudioOneShot(config)
        return true
    }

    /** #845: the SDK file player always loops; a one-shot source is cut by swapping in silence. */
    private fun scheduleLabAudioOneShot(config: LabAudioConfig) {
        labAudioStop?.let(mainHandler::removeCallbacks)
        labAudioStop = null
        if (config.loop) return
        val durationMs = LabWav.durationMs(File(config.sourcePath))
        if (durationMs == null) {
            log("lab_audio_src loop=false unreadable duration; SDK player loops")
            return
        }
        val task = Runnable {
            labAudioStop = null
            if (labAudioKey == null) return@Runnable
            runCatching {
                val silence = LabWav.ensureSilence(appContext.filesDir)
                core.setPlayFile(silence.absolutePath)
                log("lab_audio_src one-shot done after ${durationMs}ms; silence loop")
            }
        }
        labAudioStop = task
        mainHandler.postDelayed(task, durationMs)
    }

    /**
     * #845: re-assert the file source once the call is settled. Early media
     * can start the stream while a ringback tone suppresses the play file;
     * reopening here restarts the source from the beginning at answer time.
     */
    private fun labAudioResync(key: String) {
        if (labAudioKey != key || !labAudioResyncedKeys.add(key)) return
        // The session applied at call start, not the registry: an adb clear
        // mid-call must not leave the running call without its re-assert.
        val config = labAudioConfig ?: return
        // First moment the stream filters exist: this is where the record
        // file is opened (it must never be set at INVITE time, see
        // [labAudioSteps] and the tombstone in its KDoc).
        runCatching { applyLabAudioSteps(LabAudioStage.STREAM_RUNNING, config) }
            .onFailure { err -> log("lab_audio_src resync failed: ${err.javaClass.simpleName}") }
        scheduleLabAudioOneShot(config)
        log(
            "lab_audio_src resync record=${config.recordPath ?: "-"} active=true"
        )
    }

    /**
     * #845: executes the ordered steps from [labAudioSteps]. Splitting them by
     * stage is what keeps `Core.setRecordFile()` away from a stream whose
     * `soundwrite` filter does not exist yet; 1.2.0 no-record-capability
     * (REC-OFF27-BLOCKER4) refuses the RECORD_FILE step outright, so the
     * far-end recorder is never opened in lab file mode.
     */
    private fun applyLabAudioSteps(stage: LabAudioStage, config: LabAudioConfig) {
        for (step in labAudioSteps(stage, config.recordPath)) {
            when (step) {
                LabAudioStep.USE_FILES -> core.setUseFiles(true)
                LabAudioStep.PLAY_FILE -> core.setPlayFile(config.sourcePath)
                LabAudioStep.RECORD_FILE -> {
                    // 1.2.0 no-record-capability (REC-OFF27-BLOCKER4): the
                    // far-end recorder is never opened — refuse before any
                    // SDK record-file set with a non-null recordPath, so
                    // lab file mode stays play-only even when a record path
                    // was configured over adb.
                    log("lab_audio_record_refused reason=no_record_capability")
                }
            }
        }
    }

    /** #845: restores the microphone/speaker path; no-op for calls without lab audio. */
    private fun labAudioEnd(key: String) {
        if (labAudioKey != key) return
        labAudioStop?.let(mainHandler::removeCallbacks)
        labAudioStop = null
        labAudioResyncedKeys.remove(key)
        labAudioRestoreSoundcards()
        log("lab_audio_src account=$labAudioAccount active=false")
        labAudioKey = null
        labAudioAccount = null
        labAudioConfig = null
        LabAudioRegistry.markInactive()
    }

    /**
     * #845: `Core.useFiles` is process-global, so every exit path that can
     * leave file mode behind (call end, apply failure, shutdown) funnels
     * through here: clear both files first, then restore the soundcards.
     */
    private fun labAudioRestoreSoundcards() {
        runCatching { core.setRecordFile(null) }
        runCatching { core.setPlayFile(null) }
        runCatching { core.setUseFiles(false) }
    }

    /**
     * #845 shutdown path: end an active lab call and restore the soundcards
     * even when bookkeeping says nothing is active, so a half-applied
     * process-global file mode can never outlive the core.
     */
    private fun labAudioTeardown() {
        labAudioKey?.let { labAudioEnd(it) }
        labAudioRestoreSoundcards()
    }

    /**
     * Issue #59 staging, unverified on device: delegate to the SDK
     * conference surface (`Core.addToConference(Call): Int`, verified
     * by javap against linphone-sdk-android 5.4.129; that SDK has no
     * `Call.mergeIntoConference`). No caller consumes this yet. SDK
     * conference semantics may require conference-server/chatroom
     * setup; a device spike gates enablement. All keys are resolved
     * before any SDK call, so an unknown key fails closed with
     * nothing merged by this request.
     */
    override fun mergeIntoConference(keys: List<String>): Boolean {
        if (keys.isEmpty()) {
            log("mergeIntoConference refused: no calls")
            return false
        }
        val resolved = ArrayList<Call>(keys.size)
        for (key in keys) {
            val call = calls[key]
            if (call == null) {
                log("mergeIntoConference refused: unknown call")
                return false
            }
            resolved += call
        }
        val added = ArrayList<Call>(resolved.size)
        for (call in resolved) {
            val result = runCatching { core.addToConference(call) == 0 }
            if (!result.getOrDefault(false)) {
                val err = result.exceptionOrNull()
                log(if (err != null) "mergeIntoConference failed: ${err.javaClass.simpleName}" else "mergeIntoConference failed")
                // Issue #59: roll back a partial native merge — calls already
                // added are removed again so the coordinator's "preserved
                // separate" belief matches the engine state.
                for (addedCall in added) {
                    runCatching { core.removeFromConference(addedCall) }
                }
                return false
            }
            added += call
        }
        return true
    }

    /**
     * Issue #59: conference mixing via [mergeIntoConference] is unverified
     * on device (local mixing vs conference-server semantics, who hears
     * whom). Until a three-endpoint device spike proves it, this engine
     * reports no conference capability and the merge UI stays unavailable
     * rather than offering a merge that may silently not mix audio.
     */
    override fun canConference(): Boolean = false

    /** Issue #59 staging, unverified on device — see [mergeIntoConference]. */
    override fun removeParticipant(key: String): Boolean {
        val call = calls[key]
        if (call == null) {
            log("removeParticipant refused: unknown call")
            return false
        }
        val result = runCatching { core.removeFromConference(call) == 0 }
        val accepted = result.getOrDefault(false)
        if (!accepted) {
            val err = result.exceptionOrNull()
            log(if (err != null) "removeParticipant failed: ${err.javaClass.simpleName}" else "removeParticipant failed")
        }
        return accepted && calls[key] === call
    }

    override fun sendDtmf(key: String, digit: Char): Boolean {
        if (closedFlag) {
            listener.onSipLog("evensteven: sendDtmf refused: engine closed")
            return false
        }
        if (key in endedKeys) {
            return listener.sendDtmfOnce(digit, ended = true) { false }
        }
        val call = calls[key] ?: run {
            listener.onSipLog("DTMF refused: unknown call")
            return false
        }
        // Normalize/validate via shared policy before any SDK call. Do not discard
        // send failures: a non-zero/exceptional SDK result is reported as false.
        // Issue #58 step 3: while Paused, the SDK returns 0 yet transmits
        // nothing, so a locally held call is refused (one digit-free log
        // line, not sent) before the SDK call via sendDtmfOnce's guard.
        // Issue #58 step 4: also respect ended-call refusal via the same path.
        // Remote hold is refused too (#58 residual, parity with Baresip
        // which conflates remote hold into its held flag).
        return listener.sendDtmfOnce(
            digit,
            held = localPauseMarker.isLocallyPaused(key) || key in remoteHeldKeys,
            ended = key in endedKeys
        ) { call.sendDtmf(it) == 0 }
    }

    /**
     * Routes BOTH playback and capture for the SIP media session.
     *
     * liblinphone lists Bluetooth/headset playback and record as separate devices; selecting only
     * the output moves Android's communication output (bt_sco) while the VOIP_TX AudioRecord stays
     * on the built-in microphone. Output is applied first (this is what starts SCO / switches the
     * communication device on Android), then the paired capture device.
     */
    override fun setAudioRoute(key: String?, route: AudioRoute) {
        cancelBluetoothRetry()
        applyAudioRoute(key, route, mayRetry = true)
    }

    override fun movePlayerOffBluetooth(key: String, route: AudioRoute): Boolean {
        val call = calls[key]
        if (route == AudioRoute.BLUETOOTH || labAudioKey != null || closedFlag || key in endedKeys ||
            call == null || call.state != Call.State.StreamsRunning
        ) return false
        val current = call.outputAudioDevice ?: return false
        if (toAudioDeviceKind(current.type) != AudioDeviceKind.BLUETOOTH) return false
        val output = selectAudioDevices(route, current.id).output ?: return false
        if (toAudioDeviceKind(output.type) == AudioDeviceKind.BLUETOOTH) return false
        cancelBluetoothRetry()
        if (bluetoothLinkWait.pendingKey == key) bluetoothLinkWait.cancel()
        cancelPlayerRebuild()
        releaseLocalPlayback(key, "route tap")
        playerMovedOffBluetoothKey = key
        // The link may drop as soon as the player leaves it. That is wanted now:
        // the dead-link recovery must not bring the call back to the headset.
        setBluetoothCycle(key, BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH)
        call.outputAudioDevice = output
        log("audio player moved to ${route.name} before the headset is released")
        return true
    }

    private fun cancelBluetoothRetry(callKey: String? = null) {
        val pending = pendingBluetoothRetry ?: return
        if (callKey != null && pending.first != callKey) return
        mainHandler.removeCallbacks(pending.second)
        pendingBluetoothRetry = null
    }

    /**
     * #831 preselect: choose the Bluetooth device while dialling or
     * ringing, before the SDK opens its streams, so they open once on
     * the headset instead of opening on phone devices at Connected and
     * again after the post-ACTIVE Telecom echo apply (stream
     * close/reopen churn, ~0.6s lost uplink at call start). RFC 3261
     * §13.2.1: the INVITE/answer offer-answer exchange is unchanged —
     * this only chooses the local rendering device before the stream
     * starts; early media/ringback therefore renders on Bluetooth when
     * a headset is present and never on the loudspeaker.
     *
     * Gated on a real Bluetooth playback device being listed (one
     * reload+reselect while SCO is still opening) and on
     * BLUETOOTH_CONNECT, so a headset-less call keeps today's default
     * path unchanged and a preselect can never fall through
     * applyAudioRoute's no-device fallback/release path mid-dial.
     * Lab-fed calls never reach here (callers check labAudioBegin, and
     * applyAudioRoute's own lab guard returns first anyway).
     */
    // #831 outgoing playback hold: cached BluetoothHeadset profile proxy,
    // requested lazily (see bluetoothHeadsetProxyOrNull).
    private var bluetoothHeadsetProxy: BluetoothHeadset? = null
    private var bluetoothHeadsetProxyRequested = false

    /**
     * #831: assert the Bluetooth comm device before the INVITE so SCO is
     * opening (and its device listed) early; this shortens the playback
     * hold window but cannot replace it. No-op when the comm device
     * already is Bluetooth, no SCO/BLE comm device is available, or
     * BLUETOOTH_CONNECT is denied. Keyless: no route cycle is touched.
     */
    private fun preselectCommDeviceForDial() {
        if (closedFlag || shutdownInProgress) return
        if (!BluetoothAudioRoutePolicy.shouldAssertBluetoothCommDeviceForDial(
                permissionGranted = bluetoothConnectGrantedForReassert(),
                commDeviceIsBluetooth = bluetoothCommDeviceActive(),
                scoDeviceAvailable = bluetoothScoDeviceAvailable()
            )
        ) {
            return
        }
        reassertBluetoothCommunicationDevice()
    }

    /** True when an SCO/BLE-headset communication device is available to assert. */
    private fun bluetoothScoDeviceAvailable(): Boolean = runCatching {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return false
        am.availableCommunicationDevices.any { device ->
            device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                device.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        }
    }.getOrDefault(false)

    /**
     * #831: true only when the headset PROFILE reports its audio link
     * CONNECTED (BluetoothHeadset.isAudioConnected). This is the release
     * signal for the outgoing playback hold — deliberately NOT the app's
     * comm-device "matched" line or any device listing, which device
     * proof (S20, be5a48ecd) showed firing before the link was up.
     * Needs BLUETOOTH_CONNECT (gated first, fail-closed under
     * runCatching). Proxy not ready yet => false (the hold arms and the
     * poller samples again every tick). LE Audio (BLE) headsets have no
     * such state: this stays false and the hold releases at the limit.
     */
    // MissingPermission: lint does not track the wrapper guard — the
    // first statement checks BLUETOOTH_CONNECT via
    // bluetoothConnectGrantedForReassert(), and the body is additionally
    // under runCatching fail-closed.
    @SuppressLint("MissingPermission")
    private fun bluetoothAudioConnectedNow(): Boolean = runCatching {
        if (!bluetoothConnectGrantedForReassert()) return false
        val proxy = bluetoothHeadsetProxyOrNull() ?: return false
        proxy.connectedDevices.any { device ->
            runCatching { proxy.isAudioConnected(device) }.getOrDefault(false)
        }
    }.getOrDefault(false)

    /**
     * #831: true when the headset PROFILE is connected (any device),
     * regardless of SCO audio state. Used only pre-API31 for hold-wanted:
     * availableCommunicationDevices does not exist there and
     * bluetoothScoDeviceAvailable() returns true unconditionally, which
     * would arm a pointless hold on headset-less API 30 devices.
     */
    @SuppressLint("MissingPermission")
    private fun bluetoothHeadsetProfileConnected(): Boolean = runCatching {
        if (!bluetoothConnectGrantedForReassert()) return false
        val proxy = bluetoothHeadsetProxyOrNull() ?: return false
        proxy.connectedDevices.isNotEmpty()
    }.getOrDefault(false)

    /**
     * #1477 WATCHEXCLUDE: a wrist watch that can take calls must not count as
     * the headset wanted for the notice; any other connected headset profile
     * device does.
     */
    @SuppressLint("MissingPermission")
    override fun connectedCallHeadsetNotWatch(): Boolean = runCatching {
        if (!bluetoothConnectGrantedForReassert()) return false
        val proxy = bluetoothHeadsetProxyOrNull() ?: return false
        proxy.connectedDevices.any { device ->
            runCatching { device.bluetoothClass?.deviceClass }.getOrDefault(0) !=
                android.bluetooth.BluetoothClass.Device.WEARABLE_WRIST_WATCH
        }
    }.getOrDefault(false)

    /**
     * #831: SCO/BLE availability for the playback-hold WANTED decision.
     * API 31+: the availableCommunicationDevices listing. Pre-API31 the
     * headset profile's connected devices are the honest wanted signal.
     */
    private fun scoDeviceAvailableForHold(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            bluetoothScoDeviceAvailable()
        } else {
            // Pre-31 the profile proxy is async: on the first call in a
            // process it is null while the request is in flight, which
            // must read as "possibly wanted" (arm; the limit bounds the
            // mistake), never as "no headset" (the ccpump DEFECTS-1 case
            // on 2216aaf7c6: first outgoing call after process start
            // never armed on API 30). Once the proxy lands, its
            // connectedDevices decide for real.
            bluetoothHeadsetProfileConnected() || bluetoothHeadsetProxyRequestInFlight()
        }

    /** True while a BluetoothHeadset profile-proxy request is in flight: headset state unknown, not "no headset". */
    private fun bluetoothHeadsetProxyRequestInFlight(): Boolean =
        bluetoothHeadsetProxy == null && bluetoothHeadsetProxyRequested

    /**
     * The cached BluetoothHeadset profile proxy, requested lazily on
     * first use. Callers pass the bluetoothConnectGrantedForReassert()
     * gate first. The requested flag comes from the return value:
     * getProfileProxy returns false on error (e.g. Bluetooth off) and
     * the listener then never fires — latching true there would strand
     * every later hold at the limit until restart. False leaves the
     * flag clear so the next sample retries.
     */
    @SuppressLint("MissingPermission")
    private fun bluetoothHeadsetProxyOrNull(): BluetoothHeadset? {
        val adapter = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)
            ?.adapter ?: return null
        if (bluetoothHeadsetProxy == null && !bluetoothHeadsetProxyRequested) {
            bluetoothHeadsetProxyRequested = adapter.getProfileProxy(
                appContext,
                object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                        if (proxy is BluetoothHeadset) bluetoothHeadsetProxy = proxy
                    }

                    override fun onServiceDisconnected(profile: Int) {
                        if (profile == BluetoothProfile.HEADSET) {
                            bluetoothHeadsetProxy = null
                            bluetoothHeadsetProxyRequested = false
                        }
                    }
                },
                BluetoothProfile.HEADSET
            )
        }
        return bluetoothHeadsetProxy
    }

    // #831 outgoing playback hold (playback gain only; mic/mute untouched):
    // while an outgoing call's Bluetooth audio link is still coming up, the
    // SDK can open the voice path on the handset and play far-end sound
    // there for a few hundred ms. Holding playback gain at -80 dB from
    // INVITE until the headset profile reports audio CONNECTED (or the
    // limit) keeps that sound off the earpiece. Gain is core-global in the
    // SDK, so records are per call over one captured gain: the gain is
    // captured by the first held call and restored when the last record
    // goes. A route tap to a non-Bluetooth route, an unmute, call end, or
    // a lost headset releases at once (call sites in applyAudioRoute,
    // setMute, finishCall, and the poller below).
    private val playbackHold = PlaybackHoldState(
        nowMs = { SystemClock.elapsedRealtime() },
        getGainDb = { runCatching { core.getPlaybackGainDb() }.getOrDefault(0f) },
        setGainDb = { db -> runCatching { core.setPlaybackGainDb(db) } }
    )
    private val playbackHoldTasks = mutableMapOf<String, Runnable>()

    // True while resetMicForNewCall drives setMute(false) itself: an
    // engine-initiated mic reset is not a user unmute and must not
    // release playback holds (it fires inside INVITE bind, after the
    // hold is armed).
    private var internalMuteReset = false

    private fun holdLocalPlayback(key: String) {
        if (playbackHold.arm(key)) log("playback hold started")
    }

    private fun releaseLocalPlayback(key: String, why: String) {
        val heldMs = playbackHold.release(key) ?: return
        playbackHoldTasks.remove(key)?.let { mainHandler.removeCallbacks(it) }
        log("playback hold released: cause=$why heldMs=$heldMs")
    }

    private fun releaseAllPlaybackHolds(why: String) {
        for (heldKey in playbackHold.keys()) {
            releaseLocalPlayback(heldKey, why)
        }
    }

    /**
     * #831: true when Android's current communication device is a BLE
     * (LE Audio) headset. Such headsets never report
     * BluetoothHeadset.isAudioConnected, so without this the hold would
     * always wait out the whole limit; with output really routed to
     * Bluetooth it releases on the same terms as SCO. No LE headset was
     * available to test (noted in the PR).
     */
    private fun commDeviceIsBleHeadset(): Boolean = runCatching {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return false
        am.communicationDevice?.type == AudioDeviceInfo.TYPE_BLE_HEADSET
    }.getOrDefault(false)

    /** #831: true when the SDK's current output device for this call is Bluetooth — playback is really routed to the headset. */
    private fun outputIsBluetooth(call: Call): Boolean {
        val type = call.outputAudioDevice?.type ?: return false
        return toAudioDeviceKind(type) == AudioDeviceKind.BLUETOOTH
    }

    private fun schedulePlaybackHoldGate(key: String, call: Call) {
        playbackHoldTasks.remove(key)?.let { mainHandler.removeCallbacks(it) }
        val startedMs = playbackHold.startedMs(key) ?: return
        var routedSinceMs = -1L
        lateinit var task: Runnable
        task = Runnable {
            if (!playbackHold.isHeld(key)) return@Runnable
            if (closedFlag || shutdownInProgress || key in endedKeys || calls[key] !== call) {
                releaseLocalPlayback(key, "call ended")
                return@Runnable
            }
            if (!scoDeviceAvailableForHold()) {
                releaseLocalPlayback(key, "headset lost")
                return@Runnable
            }
            // #831: profile-connected alone is not enough — the SDK output
            // must really be routed to Bluetooth first (S25 proof: profile
            // connected at 369 ms, output moved at 491 ms, ~50 ms leaked).
            // Sustained-routed tracking: SDK output selection can flip
            // before Android really closes the earpiece (S25: 114/127 ms
            // gaps), so release needs the routed state held briefly.
            val routedNow = outputIsBluetooth(call) && bluetoothCommDeviceActive() &&
                (bluetoothAudioConnectedNow() || commDeviceIsBleHeadset())
            if (routedNow) {
                if (routedSinceMs < 0L) routedSinceMs = SystemClock.elapsedRealtime()
            } else {
                routedSinceMs = -1L
            }
            val routedForMs = if (routedSinceMs < 0L) 0L else SystemClock.elapsedRealtime() - routedSinceMs
            if (BluetoothAudioRoutePolicy.shouldReleasePlaybackHold(
                    headsetAudioConnected = bluetoothAudioConnectedNow(),
                    outputIsBluetooth = outputIsBluetooth(call),
                    commDeviceIsBleHeadset = commDeviceIsBleHeadset(),
                    commDeviceIsBluetooth = bluetoothCommDeviceActive(),
                    routedForMs = routedForMs
                )
            ) {
                releaseLocalPlayback(key, "headset connected and routed")
                return@Runnable
            }
            val elapsedMs = SystemClock.elapsedRealtime() - startedMs
            if (BluetoothAudioRoutePolicy.playbackHoldExpired(elapsedMs)) {
                releaseLocalPlayback(key, "limit")
                return@Runnable
            }
            mainHandler.postDelayed(task, BluetoothAudioRoutePolicy.PLAYBACK_HOLD_POLL_MS)
        }
        playbackHoldTasks[key] = task
        mainHandler.post(task)
    }

    private fun preselectBluetoothDevices(key: String, call: Call) {
        if (closedFlag || shutdownInProgress) return
        if (!bluetoothConnectGrantedForReassert()) return
        var selection = selectAudioDevices(AudioRoute.BLUETOOTH, call.outputAudioDevice?.id)
        if (selection.output == null) {
            runCatching { core.reloadSoundDevices() }
            selection = selectAudioDevices(AudioRoute.BLUETOOTH, call.outputAudioDevice?.id)
        }
        if (selection.output == null) {
            log("bluetooth preselect skipped: no BT output listed")
            return
        }
        applyAudioRoute(key, AudioRoute.BLUETOOTH, mayRetry = false)
    }

    private fun applyAudioRoute(key: String?, route: AudioRoute, mayRetry: Boolean) {
        val linkWaitDone = bluetoothLinkWaitDone
        bluetoothLinkWaitDone = false
        // #845: a lab-fed call runs the SDK's file filters instead of
        // soundcards; device route changes would fight that graph. This is
        // the only place that selects output/capture devices, so returning
        // here is what keeps every route request (earpiece/headset/speaker/
        // Bluetooth) from opening a local playback device.
        if (labAudioKey != null) {
            log("lab_audio_src route request ignored while lab audio is active")
            return
        }
        val call = if (key == null) core.currentCall else calls[key] ?: return
        // #831: moving this call to a non-Bluetooth route ends its outgoing
        // playback hold at once — a route tap wins over the hold.
        if (route != AudioRoute.BLUETOOTH) {
            val heldKey = key ?: call?.let { keyOf(it) }
            if (heldKey != null) releaseLocalPlayback(heldKey, "route tap")
        }
        // The link may have come up during the wait and killed the phone player,
        // so leaving the wait needs a player check even if the output is unchanged.
        val linkWaitCancelled = route != AudioRoute.BLUETOOTH && bluetoothLinkWait.pendingKey != null &&
            (key == null || bluetoothLinkWait.pendingKey == key)
        if (route != AudioRoute.BLUETOOTH) {
            // Another call's wait stays: that call still wants the headset.
            if (linkWaitCancelled) bluetoothLinkWait.cancel()
        } else if (key != null && bluetoothLinkWait.pendingKey == key) {
            return // already requested; the end of the wait applies it
        }
        // #831: the SDK must accept the new device again before it is applied below.
        // Repeated applies of one route must not lose the check they cancel here.
        // A player that was moved ahead of this apply has not been checked yet.
        val playerCheckWasPending = pendingPlayerRebuild != null || playerRebuildWindowEnd != null || linkWaitCancelled ||
            (key != null && playerMovedOffBluetoothKey == key)
        playerMovedOffBluetoothKey = null
        if (route != AudioRoute.BLUETOOTH) cancelPlayerRebuild()
        // #831 D1: returning to Bluetooth after leaving it must re-assert the
        // communication device BEFORE the SDK applies (and restarts) its
        // output stream, so the new stream opens on a live SCO link instead of
        // looping on a disconnected one. First-time Bluetooth is left to
        // Telecom, which establishes SCO itself (BT1/BT3 pass).
        // #831 D4: that is not enough at call start — a fresh call has cycle
        // NEVER (later echoes ON_BLUETOOTH), so D1 never fires when Telecom
        // reports Bluetooth before SCO is up and the framework then moves the
        // player stream away. Feed the live comm-device observation into the
        // D4 rule here, before any SDK device apply, so a Bluetooth request
        // on a dead comm link re-asserts SCO first (one shared call site).
        val cycleBefore = bluetoothCycle(key)
        val commDeviceIsBluetoothBeforeApply = bluetoothCommDeviceActive()
        if (commDeviceIsBluetoothBeforeApply && key != null) {
            // SCO observed live: end the mismatch episode (fresh budget for
            // the next dead-comm episode).
            bluetoothDeadCommReapplyBookkeeping.resetEpisode(key)
        }
        var reassertAccepted = false
        if (!linkWaitDone && (BluetoothAudioRoutePolicy.shouldReassertCommunicationDevice(route, cycleBefore) ||
            BluetoothAudioRoutePolicy.shouldReassertCommunicationDeviceWhenCommNotBluetooth(
                appliedIsBluetooth = route == AudioRoute.BLUETOOTH,
                commDeviceIsBluetooth = commDeviceIsBluetoothBeforeApply
            ))
        ) {
            reassertAccepted = reassertBluetoothCommunicationDevice()
        }
        if (linkWaitDone) {
            reassertAccepted = true
        } else if (key != null && call != null && BluetoothAudioRoutePolicy.shouldWaitForBluetoothLink(
                requestAccepted = reassertAccepted,
                streamsRunning = call.state == Call.State.StreamsRunning,
                commDeviceIsBluetooth = bluetoothCommDeviceActive()
            )
        ) {
            waitForBluetoothLink(key, call, mayRetry)
            return
        }
        val currentOutput = if (call != null) call.outputAudioDevice else core.outputAudioDevice
        var selection = selectAudioDevices(route, currentOutput?.id)
        if (BluetoothAudioRoutePolicy.shouldReloadForMissingOutput(selection.output != null)) {
            val now = android.os.SystemClock.elapsedRealtime()
            val previousRefresh = lastBluetoothDeviceRefresh
            if (BluetoothRetryPolicy.shouldRefresh(now, previousRefresh)) {
                lastBluetoothDeviceRefresh = now
                core.reloadSoundDevices()
                selection = selectAudioDevices(route, currentOutput?.id)
                if (debugBuild) {
                    val types = core.extendedAudioDevices.map { it.type.name }.distinct().sorted()
                    log("audio device refresh: route=${route.name} playback available=${selection.output != null}; types=$types")
                }
            }
        }
        val output = selection.output
        if (output == null) {
            val keyActive = key != null && call != null && key !in endedKeys &&
                core.currentCall?.let(::keyOf) == key
            // shouldScheduleRetry already implies key != null via keyActive; the conjunct
            // re-narrows `key` inside the block exactly as the pre-extraction condition did.
            if (BluetoothRetryPolicy.shouldScheduleRetry(route, mayRetry, keyActive) && key != null) {
                val scheduleNow = android.os.SystemClock.elapsedRealtime()
                val delayMs =
                    BluetoothRetryPolicy.retryDelayMs(scheduleNow, lastBluetoothDeviceRefresh)
                val task = Runnable {
                    pendingBluetoothRetry = null
                    if (!closedFlag && key !in endedKeys && calls[key] === call && core.currentCall?.let(::keyOf) == key) {
                        applyAudioRoute(key, AudioRoute.BLUETOOTH, mayRetry = false)
                    }
                }
                pendingBluetoothRetry = key to task
                mainHandler.postDelayed(task, delayMs)
            }
            // No playback device for the requested route: fall back to the core default
            // output instead of leaving the previous (possibly stale) route selected.
            // Capture is deliberately left unchanged. The pinned 5.4.129 SDK is not in
            // this seat's Gradle caches, so defaultOutputAudioDevice is not javap-verified
            // here (VM132); core.outputAudioDevice is the in-tree precedent for Core
            // playback access (currentOutput above and the apply branch below).
            val fallback = SipAudioDevicePolicy.withFallbackOutput(
                selection,
                core.defaultOutputAudioDevice ?: core.outputAudioDevice
            ).output
            log(SipAudioDevicePolicy.describe(route = route, outputType = fallback?.type?.let(::toAudioDeviceKind), inputType = selection.input?.type?.let(::toAudioDeviceKind), inputMatchesRoute = selection.inputMatchesRoute, outputPresent = selection.output != null))
            // BT-SCO silent-call guard: release a stuck Bluetooth comm
            // device BEFORE applying the fallback, then tell the SDK the
            // Android route changed so mic/player restart on the fallback.
            // Keyed on the APPLIED fallback device, not the requested
            // route: a Bluetooth request that fell back to a non-Bluetooth
            // default output must release too (checker note on #576).
            val appliedRoute =
                if (fallback != null && toAudioDeviceKind(fallback.type) == AudioDeviceKind.BLUETOOTH) {
                    AudioRoute.BLUETOOTH
                } else {
                    AudioRoute.EARPIECE
                }
            val btRelease = releaseBluetoothCommDeviceIfNeeded(
                appliedRoute, key,
                // A Bluetooth request that fell back must not pin the call to the phone.
                clearFailedBefore = !mayRetry && route != AudioRoute.BLUETOOTH
            )
            if (fallback != null) {
                if (call != null) {
                    call.outputAudioDevice = fallback
                } else {
                    core.outputAudioDevice = fallback
                }
            }
            if (BluetoothAudioRoutePolicy.shouldNotifyAudioRouteChanged(btRelease)) {
                runCatching { core.audioRouteChanged() }
            }
            val commDeviceIsBluetooth = bluetoothCommDeviceActive()
            val appliedIsBluetooth = appliedRoute == AudioRoute.BLUETOOTH
            val linkUnproven = appliedIsBluetooth &&
                cycleBefore == BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH && !reassertAccepted
            // #831 D1 honest log: never print the matched/CONFIRMED shape for
            // Bluetooth while Android's communication device is not Bluetooth.
            if (appliedIsBluetooth &&
                (linkUnproven || !BluetoothAudioRoutePolicy.commDeviceMatchesRoute(true, commDeviceIsBluetooth))
            ) {
                log("Audio route ${route.name}: unavailable; communication device is not Bluetooth")
            }
            publishAudioRouteReport(
                key ?: call?.let(::keyOf), route, selection,
                commDeviceStillBluetooth = btRelease == BluetoothAudioRoutePolicy.Release.STUCK,
                commDeviceIsBluetooth = commDeviceIsBluetooth,
                appliedIsBluetooth = appliedIsBluetooth,
                linkUnproven = linkUnproven
            )
            setBluetoothCycle(key, BluetoothAudioRoutePolicy.settledCycle(bluetoothCycle(key), appliedIsBluetooth, reassertAccepted))
            // #831 (S20 repro: Speaker -> Phone lands on Bluetooth): a
            // non-Bluetooth request whose selection missed fell back to
            // a different route (typically the Bluetooth default output
            // on a headset-connected call) — schedule ONE delayed
            // re-apply of the REQUESTED route (list may have settled),
            // or the user stays on the fallback behind an unavailable
            // publish forever. mayRetry=false there bounds it to once.
            if (BluetoothAudioRoutePolicy.shouldRetryRequestedRouteAfterFallback(
                    requested = route, appliedFallback = appliedRoute,
                    mayRetry = mayRetry, keyActive = keyActive
                ) && key != null
            ) {
                scheduleRequestedRouteRetry(key, call, route)
            }
            armRequestedRouteRetryOnMismatch(
                key ?: call?.let(::keyOf), route, mayRetry, appliedIsBluetooth, commDeviceIsBluetooth
            )
            if (call != null && playerCheckWasPending && route != AudioRoute.BLUETOOTH) {
                schedulePlayerRebuild(call, BluetoothAudioRoutePolicy.PLAYER_REBUILD_MAX_WAITS)
            }
            return
        }
        // BT-SCO silent-call guard (see fallback branch): a non-Bluetooth
        // route must not leave Android's comm device on a dead BT SCO.
        val btRelease = releaseBluetoothCommDeviceIfNeeded(route, key, clearFailedBefore = !mayRetry)
        // Read before the assignment below: afterwards the SDK reports the new device.
        val previousOutputKind = currentOutput?.type?.let(::toAudioDeviceKind)
        // A rebuild on the phone's player may still have the SDK's route changes off;
        // the headset's player and microphone need them on. A rebuild that is already
        // on the headset keeps its window: a repeated apply must not cut it short.
        if (route == AudioRoute.BLUETOOTH && previousOutputKind != AudioDeviceKind.BLUETOOTH) {
            closePlayerRebuildWindow()
        }
        if (call != null) {
            call.outputAudioDevice = output
        } else {
            core.outputAudioDevice = output
        }
        val input = selection.input
        if (input != null) {
            if (call != null) {
                call.inputAudioDevice = input
            } else {
                core.inputAudioDevice = input
            }
        }
        if (call != null && BluetoothAudioRoutePolicy.shouldCheckPlayerAfterSwitch(
                previousOutput = previousOutputKind,
                appliedOutput = toAudioDeviceKind(output.type),
                streamsRunning = call.state == Call.State.StreamsRunning,
                checkWasPending = playerCheckWasPending && route != AudioRoute.BLUETOOTH
            )
        ) {
            schedulePlayerRebuild(call, BluetoothAudioRoutePolicy.PLAYER_REBUILD_MAX_WAITS)
        }
        maybeRunCaptureProbe(key, route)
        val commDeviceIsBluetooth = bluetoothCommDeviceActive()
        val appliedIsBluetooth = toAudioDeviceKind(output.type) == AudioDeviceKind.BLUETOOTH
        val linkUnproven = appliedIsBluetooth &&
            cycleBefore == BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH && !reassertAccepted
        // #831 D1 honest log: never print the matched/CONFIRMED shape for
        // Bluetooth while Android's communication device is not Bluetooth.
        if (appliedIsBluetooth &&
            (linkUnproven || !BluetoothAudioRoutePolicy.commDeviceMatchesRoute(true, commDeviceIsBluetooth))
        ) {
            log("Audio route ${route.name}: unavailable; communication device is not Bluetooth")
        } else {
            log(SipAudioDevicePolicy.describe(route = route, outputType = toAudioDeviceKind(output.type), inputType = input?.type?.let(::toAudioDeviceKind), inputMatchesRoute = selection.inputMatchesRoute, outputPresent = selection.output != null))
        }
        if (BluetoothAudioRoutePolicy.shouldNotifyAudioRouteChanged(btRelease)) {
            runCatching { core.audioRouteChanged() }
        }
        publishAudioRouteReport(
            key ?: call?.let(::keyOf), route, selection,
            commDeviceStillBluetooth = btRelease == BluetoothAudioRoutePolicy.Release.STUCK,
            commDeviceIsBluetooth = commDeviceIsBluetooth,
            appliedIsBluetooth = appliedIsBluetooth,
            linkUnproven = linkUnproven
        )
        setBluetoothCycle(key, BluetoothAudioRoutePolicy.settledCycle(bluetoothCycle(key), appliedIsBluetooth, reassertAccepted))
        // #831: post-apply comm mismatch (comm device flipped/stayed
        // Bluetooth after the entry release read NOT_NEEDED) — arm one
        // requested-route retry instead of publishing unavailable forever.
        armRequestedRouteRetryOnMismatch(
            key ?: call?.let(::keyOf), route, mayRetry, appliedIsBluetooth, commDeviceIsBluetooth
        )
    }

    /**
     * #831: opens the headset player only once Android confirms the link.
     *
     * setCommunicationDevice() returns before the link is up; the documented
     * signal is OnCommunicationDeviceChangedListener
     * (https://developer.android.com/reference/android/media/AudioManager#setCommunicationDevice(android.media.AudioDeviceInfo)).
     * On the S20 a player opened earlier is disconnected when the link comes up,
     * and reopening it takes 0.4-1.6 s. Without a confirmation it opens after
     * [BluetoothAudioRoutePolicy.BLUETOOTH_LINK_TIMEOUT_MS].
     */
    private fun waitForBluetoothLink(key: String, call: Call, mayRetry: Boolean) {
        bluetoothLinkWait.start(key) { end, waitedMs ->
            // A call held meanwhile still gets its device, or it resumes on the wrong one.
            if (closedFlag || shutdownInProgress || key in endedKeys || calls[key] !== call) return@start
            log("bluetooth link wait ended: confirmed=${bluetoothCommDeviceActive()}, ${end.word} after $waitedMs ms")
            bluetoothLinkWaitDone = true
            applyAudioRoute(key, AudioRoute.BLUETOOTH, mayRetry)
        }
    }

    /** True when Android's communication device is a Bluetooth SCO/BLE headset. */
    private fun bluetoothCommDeviceActive(): Boolean = runCatching {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                am.communicationDevice?.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        } else {
            @Suppress("DEPRECATION") am.isBluetoothScoOn
        }
    }.getOrDefault(false)

    private fun bluetoothCycle(key: String?): BluetoothAudioRoutePolicy.Cycle =
        bluetoothCycleByKey[key ?: ""] ?: BluetoothAudioRoutePolicy.Cycle.NEVER

    private fun setBluetoothCycle(key: String?, cycle: BluetoothAudioRoutePolicy.Cycle) {
        bluetoothCycleByKey[key ?: ""] = cycle
        // Leaving the applied-Bluetooth state ends the mismatch episode.
        if (cycle != BluetoothAudioRoutePolicy.Cycle.ON_BLUETOOTH && key != null) {
            bluetoothDeadCommReapplyBookkeeping.resetEpisode(key)
        }
    }

    /**
     * Fresh BLUETOOTH_CONNECT check for engine-initiated re-asserts (API 31+
     * only; pre-31 legacy SCO needs no runtime permission). The coordinator
     * already refuses denied Bluetooth taps before dispatch (#56 slice 7);
     * this keeps the D4 callback-driven path from ever becoming a
     * permission bypass or an exception-thrash loop. Category-only: no
     * permission state is cached or logged beyond granted/not-granted.
     */
    private fun bluetoothConnectGrantedForReassert(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    }

    /**
     * #831 D4 event seam: schedule ONE posted re-apply for [call] when the
     * last applied route is Bluetooth (cycle ON_BLUETOOTH) but Android's
     * comm device reads non-Bluetooth — the framework moved the stream and
     * no Telecom route change will re-drive the apply. Every guard of the
     * pending-retry Runnable is rechecked inside the posted block (the
     * world can change between callback and execution): live owned current
     * call identity, not ended, no shutdown, still ON_BLUETOOTH, no pending
     * Bluetooth retry for the key (that retry heals instead; cancelling it
     * would lose reconnect recovery), comm device still not Bluetooth, and
     * BLUETOOTH_CONNECT still granted. Bounded attempts per mismatch
     * episode (BluetoothDeadCommReapplyBookkeeping, reset on a
     * comm-Bluetooth observation or leaving Bluetooth) bound
     * SCO-negotiation callback storms without the old one-shot hole.
     *
     * #831-followup P2: NO comm-device decision is made at callback time.
     * A callback that reads the comm device as Bluetooth may simply precede
     * the clear landing (no later callback would then re-drive this), so the
     * event always claims and posts a recheck; the comm read, and the
     * episode reset on a Bluetooth observation, happen only inside the
     * posted block. #831-followup P1: the claim is released in `finally`
     * when the posted attempt finishes, so a finished attempt that left the
     * comm device non-Bluetooth does not silently swallow the next distinct
     * callback — the retained episode count, not a stale set entry, is the
     * bound.
     */
    private fun scheduleBluetoothDeadCommReapply(call: Call) {
        if (closedFlag || shutdownInProgress) return
        val key = keyOf(call) ?: return
        if (key in endedKeys || calls[key] !== call) return
        if (bluetoothCycle(key) != BluetoothAudioRoutePolicy.Cycle.ON_BLUETOOTH) return
        if (pendingBluetoothRetry?.first == key || bluetoothLinkWait.pendingKey == key) return
        if (!bluetoothConnectGrantedForReassert()) {
            log("bluetooth comm device auto-reapply skipped: BLUETOOTH_CONNECT not granted")
            return
        }
        if (!bluetoothDeadCommReapplyBookkeeping.tryClaim(key)) return
        mainHandler.post {
            try {
                if (closedFlag || shutdownInProgress) return@post
                if (key in endedKeys || calls[key] !== call) return@post
                if (core.currentCall?.let(::keyOf) != key) return@post
                if (bluetoothCycle(key) != BluetoothAudioRoutePolicy.Cycle.ON_BLUETOOTH) return@post
                if (pendingBluetoothRetry?.first == key) return@post
                val commDeviceIsBluetoothNow = bluetoothCommDeviceActive()
                if (commDeviceIsBluetoothNow) {
                    bluetoothDeadCommReapplyBookkeeping.resetEpisode(key)
                    return@post
                }
                if (!BluetoothAudioRoutePolicy.shouldReassertCommunicationDeviceWhenCommNotBluetooth(
                        appliedIsBluetooth = true,
                        commDeviceIsBluetooth = commDeviceIsBluetoothNow
                    )
                ) return@post
                if (!bluetoothConnectGrantedForReassert()) return@post
                bluetoothDeadCommReapplyBookkeeping.recordAttempt(key)
                applyAudioRoute(key, AudioRoute.BLUETOOTH, mayRetry = false)
            } finally {
                bluetoothDeadCommReapplyBookkeeping.finishClaim(key)
            }
        }
    }

    /**
     * #831 D5: run the debug capture probe once per armed call, right after
     * the Bluetooth capture device was applied. The microphone read runs on a
     * worker thread (never the main looper); the log lines are posted back to
     * the main thread so the listener sees them where every other engine line
     * is delivered. Logs integer energy only - see [CaptureEnergyProbe].
     */
    private fun maybeRunCaptureProbe(key: String?, route: AudioRoute) {
        if (key == null) return
        if (!CaptureProbePolicy.shouldProbe(
                debugBuild = debugBuild,
                routeIsBluetooth = route == AudioRoute.BLUETOOTH,
                callActive = calls[key] != null && key !in endedKeys,
                dialedUser = if (key in captureProbeArmedKeys) CaptureProbePolicy.RECORDER_EXTENSION else null,
            )
        ) {
            return
        }
        if (!captureProbeRanKeys.add(key)) return
        // Settle first: the first Bluetooth apply of a call lands ~200 ms before
        // StreamsRunning, and the probe must not race the SDK's own capture open.
        // Every guard is rechecked inside the posted block (the call can end or
        // leave Bluetooth meanwhile), mirroring the #831 D4 posted-reapply style.
        mainHandler.postDelayed({
            if (closedFlag || key in endedKeys) return@postDelayed
            val call = calls[key] ?: return@postDelayed
            if (runCatching { call.state }.getOrNull() != Call.State.StreamsRunning) return@postDelayed
            if (bluetoothCycle(key) != BluetoothAudioRoutePolicy.Cycle.ON_BLUETOOTH) return@postDelayed
            // SDK-side state at probe time, main thread (Core is not thread-safe).
            // One line, no audio: the values separate a mute/gain cause from the
            // device/rate causes the energy rows measure.
            log(
                "capture_probe sdk mic_enabled=${core.isMicEnabled} aec=${core.isEchoCancellationEnabled}" +
                    " aec_filter=${core.echoCancellerFilterName ?: "none"} mic_gain_db=${core.micGainDb}"
            )
            val executor = captureProbeExecutor
                ?: java.util.concurrent.Executors.newSingleThreadExecutor()
                    .also { captureProbeExecutor = it }
            executor.execute {
                CaptureEnergyProbe(
                    context = appContext,
                    log = { line -> mainHandler.post { log(line) } },
                ).run()
            }
        }, CAPTURE_PROBE_SETTLE_MS)
    }

    /**
     * #831 D1: re-establish the SCO communication device with the API Android
     * 12+ actually honors. The SDK's legacy `startBluetoothSco()` pair is
     * ignored while a call owns the SCO link, so a return to Bluetooth after
     * leaving it must select the device explicitly. Returns whether the
     * platform accepted the request; the honest report still reads the
     * communication device afterwards.
     */
    private fun reassertBluetoothCommunicationDevice(): Boolean {
        // Defense in depth (#56 slice 7 invariant): never drive
        // setCommunicationDevice without BLUETOOTH_CONNECT on API 31+.
        if (!bluetoothConnectGrantedForReassert()) {
            log("bluetooth comm device reassert skipped: BLUETOOTH_CONNECT not granted")
            clearSelectedCommDevice() // so that Telecom's choice of the headset counts
            return false
        }
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return false
        val accepted = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val sco = am.availableCommunicationDevices.firstOrNull { device ->
                    device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        device.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                } ?: return@runCatching false
                // Documented recovery: clear first so the platform re-negotiates
                // SCO even when the communication device never left Bluetooth
                // (the stuck-release case), then select the SCO device. When the
                // comm device is already elsewhere, no clear is needed (and none
                // can drop the call audio on a failed select).
                if (bluetoothCommDeviceActive()) am.clearCommunicationDevice()
                am.setCommunicationDevice(sco)
            } else {
                @Suppress("DEPRECATION") am.setBluetoothScoOn(true)
                @Suppress("DEPRECATION") am.startBluetoothSco()
                true
            }
        }.getOrDefault(false)
        log("bluetooth comm device reassert requested: accepted=$accepted")
        // The headset replaced this app's earlier choice of a phone device.
        if (accepted) {
            phoneCommDeviceSelected = false
            headsetCommDeviceSelected = true
        } else {
            clearSelectedCommDevice()
        }
        return accepted
    }

    /**
     * #831: move the communication device to the phone's own earpiece or speaker,
     * or to its wired headset.
     *
     * clearCommunicationDevice() only withdraws this app's choice; Android then
     * picks the device
     * (https://developer.android.com/reference/android/media/AudioManager#clearCommunicationDevice()).
     * The S20 sometimes keeps Bluetooth. The SDK's earpiece stream is then moved
     * to Bluetooth and disconnected about ten times a second, and the next
     * return to the headset starts with 0.5-1 s of silence.
     */
    private fun selectPhoneCommDevice(route: AudioRoute): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        val types = when (route) {
            AudioRoute.EARPIECE -> setOf(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
            AudioRoute.SPEAKER -> setOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
            AudioRoute.WIRED_HEADSET -> setOf(
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET
            )
            AudioRoute.BLUETOOTH -> return false
        }
        val accepted = runCatching {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.availableCommunicationDevices.firstOrNull { it.type in types }
                ?.let(am::setCommunicationDevice) ?: false
        }.getOrDefault(false)
        if (accepted) {
            phoneCommDeviceSelected = true
            headsetCommDeviceSelected = false
        }
        log("phone comm device selected for ${route.name}: accepted=$accepted")
        return accepted
    }

    /** #831: gives the choice back to Android; does nothing unless this app selected a device. */
    private fun clearSelectedCommDevice() {
        if (!phoneCommDeviceSelected && !headsetCommDeviceSelected) return
        phoneCommDeviceSelected = false
        headsetCommDeviceSelected = false
        runCatching {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            } else {
                releaseLegacySco(am)
            }
        }
    }

    /**
     * Android 11: undoes both halves of the legacy headset request.
     *
     * isBluetoothScoOn follows the flag this app set with setBluetoothScoOn(true),
     * not the link itself. stopBluetoothSco() alone leaves that flag on, so the
     * call would look as if it were still on Bluetooth after leaving it.
     */
    @Suppress("DEPRECATION")
    private fun releaseLegacySco(am: AudioManager) {
        am.stopBluetoothSco()
        am.setBluetoothScoOn(false)
        phoneCommDeviceSelected = false
        headsetCommDeviceSelected = false
    }

    /**
     * BT-SCO silent-call guard: when the requested route is not Bluetooth
     * but Android's communication device still is (a paired device refused
     * SCO, so the SDK fell back while comm routing stayed on the dead
     * link), release it so capture/playback restart on the real device.
     * NOT_NEEDED: comm device was not Bluetooth (no SDK notification
     * owed). RELEASED: released and verified non-Bluetooth. STUCK: still
     * Bluetooth afterwards (caller reports the route unavailable).
     *
     * #831 D1: `clearCommunicationDevice()` is the documented clear. The
     * previous reflective `setCommunicationDevice(null)` cannot succeed on
     * API 31+ (the parameter is @NonNull), which is why every release logged
     * `released=false` and the dead SCO stayed applied.
     */
    private fun releaseBluetoothCommDeviceIfNeeded(
        route: AudioRoute,
        key: String?,
        clearFailedBefore: Boolean
    ): BluetoothAudioRoutePolicy.Release {
        val wasBluetooth = bluetoothCommDeviceActive()
        // The headset may still be connecting: withdraw this app's choice of it,
        // or the call moves to Bluetooth after the user left it.
        if (headsetCommDeviceSelected && route != AudioRoute.BLUETOOTH && !wasBluetooth) {
            clearSelectedCommDevice()
        }
        // A selected phone device must follow the route, or it would hold the call there.
        if (phoneCommDeviceSelected && route != AudioRoute.BLUETOOTH && !wasBluetooth) {
            if (!selectPhoneCommDevice(route)) clearSelectedCommDevice()
        }
        if (!SipAudioDevicePolicy.shouldReleaseBluetoothCommDevice(route, wasBluetooth)) {
            return BluetoothAudioRoutePolicy.Release.NOT_NEEDED
        }
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val accepted = am != null && runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
                phoneCommDeviceSelected = false
                headsetCommDeviceSelected = false
                if (BluetoothAudioRoutePolicy.shouldSelectPhoneCommDevice(route, clearFailedBefore)) {
                    selectPhoneCommDevice(route)
                }
            } else {
                releaseLegacySco(am)
            }
            true
        }.getOrDefault(false)
        val stillBluetooth = bluetoothCommDeviceActive()
        val release = BluetoothAudioRoutePolicy.releaseOutcome(route, wasBluetooth, stillBluetooth)
        log("bluetooth comm device release requested: released=${release == BluetoothAudioRoutePolicy.Release.RELEASED} accepted=$accepted")
        // Record the leave even when the platform read raced to non-Bluetooth:
        // the next Bluetooth request must re-assert SCO either way.
        if (release.attempted) {
            setBluetoothCycle(key, BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH)
        }
        return release
    }

    /**
     * #831: no sound after a switch to or from Bluetooth.
     *
     * On Speaker the SDK pins its AAudio stream to the speaker while Android
     * moves it to Bluetooth. AAudio then disconnects the stream; the documented
     * answer is to close it and open a new one
     * (https://developer.android.com/ndk/guides/audio/aaudio/aaudio#disconnected-audio-stream).
     * The SDK does that about ten times a second until AudioFlinger refuses
     * another track, and gives up after 3 failed tries ("aborting restart",
     * msaaudio_player.cpp 5.4.129). From then on it has no stream, and
     * android_snd_write_set_device_id() only sets checkForDeviceChange, which
     * is read only while a stream exists: no later route change revives it.
     * The SDK reports none of this, so after every switch the player is rebuilt
     * once if none is running, after the refused tracks are freed.
     */
    private fun schedulePlayerRebuild(call: Call, waitsLeft: Int) {
        pendingPlayerRebuild?.let(mainHandler::removeCallbacks)
        val task = Runnable {
            pendingPlayerRebuild = null
            // keyOf is null once the call has ended.
            val key = keyOf(call) ?: return@Runnable
            if (closedFlag || shutdownInProgress || calls[key] !== call) return@Runnable
            if (call.state != Call.State.StreamsRunning) return@Runnable
            // The player is about to move to the headset: a rebuild now would take
            // the headset request back.
            if (bluetoothLinkWait.pendingKey == key) {
                schedulePlayerRebuild(call, waitsLeft)
                return@Runnable
            }
            val output = call.outputAudioDevice ?: return@Runnable
            val onBluetooth = toAudioDeviceKind(output.type) == AudioDeviceKind.BLUETOOTH
            // Until Android has followed the switch, the old tracks are not freed
            // and a player that looks alive may still be moved and die.
            if (onBluetooth != bluetoothCommDeviceActive() && waitsLeft > 0) {
                schedulePlayerRebuild(call, waitsLeft - 1)
            } else if (voiceCallPlayerRunning()) {
                log("audio player alive after switch to ${toAudioDeviceKind(output.type)}, no rebuild")
            } else {
                rebuildPlayerStream(call, output)
            }
        }
        pendingPlayerRebuild = task
        playerRebuildKey = keyOf(call)
        mainHandler.postDelayed(task, BluetoothAudioRoutePolicy.PLAYER_REBUILD_DELAY_MS)
    }

    /**
     * #831: whether a voice call player is running. The SDK does not report a
     * dead player, and rebuilding a live one costs 0.2-0.3 s of sound (S25).
     * Without MODIFY_AUDIO_ROUTING Android lists only started players
     * (https://developer.android.com/reference/android/media/AudioManager#getActivePlaybackConfigurations()),
     * so the SDK's stream is missing here once it gave up. Another app's voice
     * call player would hide that; this app holds the call. False if unknown.
     */
    private fun voiceCallPlayerRunning(): Boolean = runCatching {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        am.activePlaybackConfigurations.any {
            it.audioAttributes.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION
        }
    }.getOrDefault(false)

    /**
     * Makes liblinphone rebuild the call's audio stream on [output]. Local
     * only: MS2AudioStream::stop() keeps the RTP/SRTP sessions and no
     * re-INVITE is sent.
     *
     * With route changes disabled the player filter refuses the new device, and
     * MS2AudioStream::setOutputDevice() then falls back to restartStream(). The
     * SDK ignores an unchanged device, hence the step over [standIn]; the
     * restart itself runs in a later core.iterate() and uses [output].
     *
     * Route changes stay disabled until that restart is done. Otherwise the
     * teardown calls stopBluetoothSco() on the live link. The price is that the
     * new stream opens without a device id: Android routes it to the
     * communication device, so that is set to the phone's device first when
     * the call is not on Bluetooth.
     */
    private fun rebuildPlayerStream(call: Call, output: AudioDevice) {
        val others = core.extendedAudioDevices.filter {
            it.hasCapability(AudioDevice.Capabilities.CapabilityPlay) &&
                toAudioDeviceKind(it.type) != toAudioDeviceKind(output.type)
        }
        val standIn = others.firstOrNull {
            toAudioDeviceKind(it.type) in setOf(AudioDeviceKind.EARPIECE, AudioDeviceKind.SPEAKER)
        } ?: others.firstOrNull() ?: return
        log("audio player rebuild after switch to ${toAudioDeviceKind(output.type)}")
        when (toAudioDeviceKind(output.type)) {
            AudioDeviceKind.EARPIECE -> selectPhoneCommDevice(AudioRoute.EARPIECE)
            AudioDeviceKind.SPEAKER -> selectPhoneCommDevice(AudioRoute.SPEAKER)
            else -> Unit
        }
        // Posted before anything can throw: the switch is process-wide and must never stay on.
        val windowEnd = Runnable { closePlayerRebuildWindow() }
        playerRebuildWindowEnd = windowEnd
        mainHandler.postDelayed(windowEnd, BluetoothAudioRoutePolicy.PLAYER_REBUILD_WINDOW_MS)
        MediastreamerAndroidContext.disableAudioRouteChanges(true)
        playerRebuildNudge = true
        try {
            call.outputAudioDevice = standIn
            call.outputAudioDevice = output
        } finally {
            playerRebuildNudge = false
        }
    }

    /** Lets the SDK change routes again. True if a rebuild had switched that off. */
    private fun closePlayerRebuildWindow(): Boolean {
        val windowEnd = playerRebuildWindowEnd ?: return false
        mainHandler.removeCallbacks(windowEnd)
        playerRebuildWindowEnd = null
        MediastreamerAndroidContext.disableAudioRouteChanges(false)
        return true
    }

    private fun cancelPlayerRebuild(): Boolean {
        pendingPlayerRebuild?.let(mainHandler::removeCallbacks)
        pendingPlayerRebuild = null
        return closePlayerRebuildWindow()
    }

    /**
     * #831: arm the single-shot requested-route retry when a
     * non-Bluetooth apply left the comm device reading Bluetooth at
     * publish time (the release check at apply entry read NOT_NEEDED,
     * then the comm device flipped/stayed Bluetooth). The retry's
     * apply re-runs the release check with the Bluetooth comm device
     * visible at entry and clears it.
     */
    private fun armRequestedRouteRetryOnMismatch(
        resolvedKey: String?,
        route: AudioRoute,
        mayRetry: Boolean,
        appliedIsBluetooth: Boolean,
        commDeviceIsBluetooth: Boolean
    ) {
        val k = resolvedKey ?: return
        if (!BluetoothAudioRoutePolicy.shouldArmRouteRetryOnCommMismatch(
                mayRetry, appliedIsBluetooth, commDeviceIsBluetooth
            )
        ) {
            return
        }
        scheduleRequestedRouteRetry(k, calls[k], route)
    }

    /**
     * #831: one delayed re-apply of the requested route (sound-device
     * list reloaded first; mayRetry=false bounds every chain to one
     * shot). Used when an apply landed on a fallback route or left the
     * comm device mismatched — without it the requested route is
     * published unavailable and never re-driven (S20 Speaker->Phone
     * lands-on-Bluetooth repro).
     */
    private fun scheduleRequestedRouteRetry(key: String, call: Call?, route: AudioRoute) {
        val scheduleNow = android.os.SystemClock.elapsedRealtime()
        val delayMs = BluetoothRetryPolicy.retryDelayMs(scheduleNow, lastBluetoothDeviceRefresh)
        // Kept as the pending retry so that a newer route request cancels it.
        cancelBluetoothRetry()
        val task = Runnable {
            pendingBluetoothRetry = null
            if (!closedFlag && !shutdownInProgress && key !in endedKeys && calls[key] === call &&
                core.currentCall?.let(::keyOf) == key
            ) {
                runCatching { core.reloadSoundDevices() }
                applyAudioRoute(key, route, mayRetry = false)
            }
        }
        pendingBluetoothRetry = key to task
        mainHandler.postDelayed(task, delayMs)
    }

    /**
     * Additive #56 publishing: the same [SipAudioDevicePolicy.classify] result
     * that [SipAudioDevicePolicy.describe] already reasons about is mirrored
     * into call state. Only route classes cross the listener boundary - no
     * device names, products or ids. A null [callKey] (global route with no
     * current call) publishes nothing.
     */
    private fun publishAudioRouteReport(
        callKey: String?,
        route: AudioRoute,
        selection: SipAudioDevicePolicy.Selection<AudioDevice>,
        commDeviceStillBluetooth: Boolean = false,
        commDeviceIsBluetooth: Boolean = false,
        appliedIsBluetooth: Boolean = route == AudioRoute.BLUETOOTH,
        linkUnproven: Boolean = false
    ) {
        if (callKey == null) return
        // #56/#178 residual: never publish for a call that ended or was
        // replaced during device selection (mirrors the Baresip publish
        // guards); a stale confirmed route must not resurrect.
        if (callKey in endedKeys || calls[callKey] == null) return
        val classes = SipAudioDevicePolicy.effectiveRouteClasses(
            SipAudioDevicePolicy.routeClasses(route, selection) { toAudioDeviceKind(it.type) },
            commDeviceStillBluetooth
        )
        if (commDeviceStillBluetooth) {
            log("audio route reported unavailable: bluetooth comm device still active")
        }
        // #831 D1: the comm-device observation is the observable half of
        // liveness. A Bluetooth request while Android is not on Bluetooth (or
        // the reverse) is not a confirmed route, whatever the SDK device list
        // says - publish the honest unavailable shape instead of CONFIRMED.
        val honest = BluetoothAudioRoutePolicy.honestRouteClasses(
            classes, appliedIsBluetooth, commDeviceIsBluetooth, linkUnproven
        )
        if (honest != classes) {
            log("audio route reported unavailable: communication device mismatch")
        }
        // #831/#1278: an honest CONFIRMED Bluetooth report (SDK devices
        // match AND Android's comm device agrees) is the really-routed
        // signal — release this call's playback hold here, event-driven,
        // instead of waiting out the poller's settle. S25 measured the
        // matched-CONFIRMED line >=390 ms after the earpiece closed in
        // 45/45 calls; the poller (settle/limit/lost) remains as backstop.
        if (appliedIsBluetooth &&
            honest.playback == AudioRoute.BLUETOOTH &&
            honest.capture == AudioRoute.BLUETOOTH &&
            (bluetoothAudioConnectedNow() || commDeviceIsBleHeadset())
        ) {
            releaseLocalPlayback(callKey, "route confirmed")
        }
        listener.onAudioRouteReported(callKey, honest.requested, honest.playback, honest.capture)
    }

    private fun selectAudioDevices(route: AudioRoute, currentOutputId: String?) = SipAudioDevicePolicy.select(
        route = route,
        // The short list can omit the record-only half of a headset.
        devices = core.extendedAudioDevices.toList(),
        typeOf = { toAudioDeviceKind(it.type) },
        canPlay = { it.hasCapability(AudioDevice.Capabilities.CapabilityPlay) },
        canRecord = { it.hasCapability(AudioDevice.Capabilities.CapabilityRecord) },
        idOf = { it.id },
        headsetKey = { it.driverName to it.deviceName },
        currentOutputId = currentOutputId
    )

    override fun availableRoutes(): Set<AudioRoute> {
        val types = core.extendedAudioDevices
            .filter { it.hasCapability(AudioDevice.Capabilities.CapabilityPlay) }
            .map { toAudioDeviceKind(it.type) }.toSet()
        return AudioRoute.entries.filter { route -> typesOf(route).any { it in types } }
            .toSet()
            // #1165: never fabricate EARPIECE when the device list has no
            // earpiece playback (transient empty list included); the
            // coordinator unions Telecom routes for real handsets.
            .ifEmpty { setOf(AudioRoute.SPEAKER) }
    }

    // #178 F12: capture availability is record-capability based, mirroring
    // availableRoutes() on the capture domain via SipAudioDevicePolicy.inputTypes.
    override fun availableCaptureRoutes(): Set<AudioRoute> {
        val types = core.extendedAudioDevices
            .filter { it.hasCapability(AudioDevice.Capabilities.CapabilityRecord) }
            .map { toAudioDeviceKind(it.type) }.toSet()
        return AudioRoute.entries
            .filter { route -> SipAudioDevicePolicy.inputTypes(route).any { it in types } }
            .toSet()
            // #1165: mirror of availableRoutes — do not fabricate EARPIECE.
            .ifEmpty { setOf(AudioRoute.SPEAKER) }
    }

    override fun currentRoute(key: String?): AudioRoute? {
        // #178 residual F7: an explicit unknown key must not fall back to the
        // global current call (mirrors Baresip unknown-call refusal); only a
        // null key means "the current call".
        if (key != null && calls[key] == null) return null
        val call = key?.let { calls[it] } ?: core.currentCall ?: return null
        val type = toAudioDeviceKind(call.outputAudioDevice?.type ?: return null)
        return AudioRoute.entries.firstOrNull { type in typesOf(it) }
    }

    override fun headsetAudioUp(): Boolean? {
        // Null when BLUETOOTH_CONNECT is missing: the coordinator must never guess.
        if (!bluetoothConnectGrantedForReassert()) return null
        // Reuse the existing profile-audio and BLE-comm-device probes;
        // no new SCO routine is written here.
        if (commDeviceIsBleHeadset()) return true
        val up = bluetoothAudioConnectedNow()
        // The profile proxy arrives late on the first call: unknown, not down.
        return if (bluetoothHeadsetProxy == null) null else up
    }

    override fun retryHeadsetAudio(key: String) {
        if (closedFlag || shutdownInProgress || labAudioKey != null || key in endedKeys) return
        if (bluetoothLinkWait.pendingKey == key || pendingBluetoothRetry?.first == key) return
        if (bluetoothAudioConnectedNow()) return // never reopen a working link
        // Clears first when the headset is already chosen, so Android opens the link again.
        reassertBluetoothCommunicationDevice()
        setAudioRoute(key, AudioRoute.BLUETOOTH)
    }

    /**
     * #1477 repair: the headset refused the voice link, so Android keeps the
     * microphone on the refused SCO link and the other side hears nothing.
     * Release the Bluetooth communication device, reselect the phone's own
     * capture (and a dead Bluetooth playback) in the SDK, then rebuild the
     * sound stream on the phone devices with the mic-reopen hold, so the
     * microphone really opens on the phone again.
     */
    override fun restorePhoneMicrophone(key: String, allowHold: Boolean) {
        if (closedFlag || shutdownInProgress || labAudioKey != null || key in endedKeys) return
        val call = calls[key] ?: return
        if (bluetoothAudioConnectedNow() || commDeviceIsBleHeadset()) return // never touch a working link
        log("microphone restore: headset refused the voice link")
        // #1477 TWOFAULTS fault 2: the retry's link wait (~6 s) and the pending
        // Bluetooth retry would re-apply the dead link about a second after this
        // recovery, and the recovery is already disarmed. Cancel both for this
        // call and mark it off Bluetooth, exactly like leaving by hand, so the
        // next Bluetooth request re-asserts SCO instead of trusting the old cycle.
        cancelBluetoothRetry(key)
        if (bluetoothLinkWait.pendingKey == key) bluetoothLinkWait.cancel()
        setBluetoothCycle(key, BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH)
        // Release Android's Bluetooth communication device first: while it
        // stays Bluetooth, capture keeps targeting the refused SCO link.
        val release = releaseBluetoothCommDeviceIfNeeded(AudioRoute.EARPIECE, key, clearFailedBefore = true)
        // Reselect the phone's own devices in the SDK: the refused link left
        // the capture (and possibly the playback) on the dead Bluetooth device.
        val selection = selectAudioDevices(AudioRoute.EARPIECE, call.outputAudioDevice?.id)
        val outputIsDeadBluetooth = outputIsBluetooth(call) && !bluetoothAudioConnectedNow() &&
            !commDeviceIsBleHeadset()
        if (outputIsDeadBluetooth) {
            val phoneOutput = selection.output ?: listOfNotNull(
                core.defaultOutputAudioDevice, core.outputAudioDevice
            ).firstOrNull { toAudioDeviceKind(it.type) != AudioDeviceKind.BLUETOOTH }
            phoneOutput?.let { call.outputAudioDevice = it }
        }
        val inputIsBluetooth = !commDeviceIsBleHeadset() &&
            call.inputAudioDevice?.type?.let(::toAudioDeviceKind) == AudioDeviceKind.BLUETOOTH
        if (inputIsBluetooth) {
            selection.input?.let { call.inputAudioDevice = it }
        }
        if (BluetoothAudioRoutePolicy.shouldNotifyAudioRouteChanged(release)) {
            runCatching { core.audioRouteChanged() }
        }
        // #1564/#1221: neither a device change nor audioRouteChanged() builds a
        // new recorder; only the hold does. Reopen the microphone so the sound
        // stream restarts on the phone devices. An emergency call never holds:
        // the release and reselect above still free Android's microphone, and
        // the next stream start opens the recorder wherever the call is.
        if (allowHold) reopenMicCapture(key)
    }

    private fun handleCallState(call: Call, state: Call.State, message: String) {
        val detail = runCatching {
            if (call.dir == Call.Dir.Incoming) "in" else "out"
        }.getOrDefault("-")
        log("SIP state: ${state.name} [$detail]")
        // #1314: any settled or terminal callback concludes this call's in-flight
        // update transaction; callUpdateOpen() re-arms on the next sender.
        val settlingKey = keyOf(call) ?: storedKeyOf(call)
        if (settlingKey != null &&
            (state !in DIALOG_TRANSACTION_OPEN_STATES || state.isTerminal())
        ) settleOurCallUpdate(settlingKey)
        if (state in DIALOG_TRANSACTION_OPEN_STATES) openTransactionsSeen = true
        noteTransactionsIdle()
        if (pendingRebuilds.isNotEmpty() || pendingRemovals.isNotEmpty()) {
            mainHandler.post {
                drainPendingRebuilds()
                drainRemovals()
            }
        }
        // #1314 fix (3): a settled transaction (or any call-state callback) re-checks
        // the armed repair pass so a pass missed while an INVITE transaction was
        // open retries the moment it ends.
        mainHandler.post { checkRepair() }
        when (state) {
            Call.State.IncomingReceived, Call.State.IncomingEarlyMedia -> {
                val existing = storedKeyOf(call)
                if (existing != null) {
                    val ownership = calls.incomingCallOwnership(
                        event = call,
                        key = existing,
                        pointer = { it.nativePointer },
                        dialog = { it.callLog?.callId },
                        sameEndpoint = ::sameEndpointMatch
                    )
                    if (ownership == IncomingCallOwnership.SAME_CALL) {
                        // #50 early media: the ringing incoming call already has
                        // far-end media before the answer.
                        if (state == Call.State.IncomingEarlyMedia) {
                            reportEarlyMediaEncryption(existing, call)
                        }
                        return
                    }
                    // #1371: a second incoming INVITE from the same endpoint (or
                    // an SDK wrapper with a blank Call-ID and a reused native
                    // pointer) was folded into the live call. Do not drop it:
                    // report the refusal so the coordinator leaves a missed row
                    // + notice, then decline the INVITE.
                    val remote = call.remoteAddress
                    val number = remote?.username.orEmpty()
                    val displayName = remote?.displayName.orEmpty()
                    val name = displayName.ifBlank { number }
                    val accountId = resolveIncomingAccountId(call)
                    if (accountId.isNullOrBlank()) {
                        // Cannot attribute the line; keep the refusal visible as a
                        // rejected incoming call (row only, no line-specific notice)
                        // instead of dropping it.
                        log("SIP incoming suppressed: unresolved account line")
                        listener.onIncomingRejected(
                            UUID.randomUUID().toString(), number, name, "ambiguous", 0
                        )
                        runCatching { call.decline(Reason.Busy) }
                        return
                    }
                    log("SIP incoming suppressed: second call same endpoint refused busy")
                    listener.onIncomingCallSuppressed(
                        UUID.randomUUID().toString(),
                        accountId.orEmpty(),
                        number,
                        name,
                        hasVideoOffer = runCatching { call.remoteParams?.isVideoEnabled == true }.getOrDefault(false),
                        hasDisplayName = displayName.isNotBlank(),
                        accountSnapshot = null,
                        reason = "same_endpoint_different_or_ambiguous_call"
                    )
                    runCatching { call.decline(Reason.Busy) }
                    return
                }
                tapBridge?.forceSoftwareEc(call.nativePointer)
                val key = UUID.randomUUID().toString()
                calls[key] = call
                attachCallListener(key, call)
                val remote = call.remoteAddress
                val number = remote?.username.orEmpty()
                val displayName = remote?.displayName.orEmpty()
                val name = displayName.ifBlank { number }
                val exactAccount = runCatching { call.params?.account }.getOrNull()
                val exactId = exactAccount?.let { accountIdOf(it) }
                val to = call.toAddress
                val entries = accountMeta.entries.map { (id, meta) ->
                    IncomingAccountBinder.Entry(
                        accountId = id,
                        username = meta.cleanUser,
                        domain = meta.domain.trim()
                    )
                }
                val resolved = IncomingAccountBinder.resolve(
                    exactId = exactId,
                    toUser = to?.username,
                    toDomain = to?.domain,
                    accounts = entries
                )
                if (resolved !is IncomingAccountBinder.Result.Exact) {
                    val tier = if (resolved is IncomingAccountBinder.Result.Ambiguous) {
                        "ambiguous"
                    } else {
                        "unresolved"
                    }
                    val candidates = if (resolved is IncomingAccountBinder.Result.Ambiguous) {
                        resolved.candidates
                    } else {
                        0
                    }
                    log("Incoming SIP rejected: $tier local account (candidates=$candidates)")
                    // #49: make the refusal visible (coordinator logs + history);
                    // no account was chosen and no default substituted.
                    listener.onIncomingRejected(key, number, name, tier, candidates)
                    runCatching { call.decline(Reason.Declined) }
                    return
                }
                val accountId = resolved.accountId
                // Issue #50: refuse an unencrypted offer here, before the
                // phone rings. Checking after the answer is too late: the
                // 200 OK opens the stream and plain RTP leaves the phone.
                val requiredMode = accountMeta[accountId]?.let { meta ->
                    EncryptionGuard.requiredEncryption(
                        meta.mediaEncryption, meta.mediaEncryptionMandatory,
                    )
                }
                if (EncryptionGuard.refusesOffer(requiredMode, offeredEncryption(call, requiredMode))) {
                    log("Incoming SIP rejected: encryption required, unencrypted media offered (488)")
                    listener.onIncomingRejected(
                        key, number, name, EncryptionGuard.REJECTED_UNPROTECTED_OFFER, candidates = 0
                    )
                    // RFC 3261 section 21.4.26: 488 Not Acceptable Here.
                    runCatching { call.decline(Reason.NotAcceptable) }
                    return
                }
                // #49: capture the resolved meta ONCE and derive every pin
                // (encryption, required-by-key, relay, snapshot incl. the
                // audio-only verdict) from that single value, so a concurrent
                // syncAccounts removal cannot split the pins mid-callback.
                val pinnedMeta = accountMeta[accountId]
                val pinnedEncryption =
                    pinnedMeta?.mediaEncryption ?: SipMediaEncryption.NONE
                incomingPins[key] = accountId to pinnedEncryption
                callAccountByKey[key] = accountId
                pinnedMeta?.let { meta ->
                    EncryptionGuard.requiredEncryption(
                        meta.mediaEncryption, meta.mediaEncryptionMandatory,
                    )?.let { required -> requiredByKey[key] = required }
                    socksTurnBindings[accountId]?.let { binding ->
                        callSocksTurnBindingByKey[key] = accountId to binding
                    }
                    if (MediaRelayGuard.requiredRelay(meta.mediaRelayPolicy) && accountId !in socksTurnBindings) {
                        relayRequiredByKey.add(key)
                    }
                }
                val hasVideo = call.remoteParams?.isVideoEnabled == true
                log("<- ${if (hasVideo) "VIDEO " else ""}INVITE received")
                // #49: pin the displayed identity/policy from the same meta
                // read as the enforcement pins above. accountMeta only holds
                // enabled, synced accounts, so enabledAtPin is true here.
                val snapshot = pinnedMeta?.let { meta ->
                    incomingAccountSnapshot(meta, pinnedEncryption)
                }
                listener.onIncomingCall(
                    key, accountId, number, name,
                    hasVideoOffer = hasVideo,
                    hasDisplayName = displayName.isNotBlank(),
                    accountSnapshot = snapshot
                )
                // #50 early media: the call was created straight into early media
                // (no IncomingReceived first), so report for this key now that
                // the coordinator knows it.
                if (state == Call.State.IncomingEarlyMedia) reportEarlyMediaEncryption(key, call)
            }

            Call.State.OutgoingRinging -> {
                tapBridge?.forceSoftwareEc(call.nativePointer)
                keyOf(call)?.let { listener.onCallRinging(it, earlyMedia = false) }
            }

            Call.State.OutgoingEarlyMedia -> {
                keyOf(call)?.let { key ->
                    listener.onCallRinging(key, earlyMedia = true)
                    // #50 early media: far-end sound already flows before the
                    // answer, so report the negotiated encryption now instead
                    // of waiting for Connected/StreamsRunning.
                    reportEarlyMediaEncryption(key, call)
                }
            }

            Call.State.Connected, Call.State.StreamsRunning -> {
                val key = keyOf(call) ?: return
                // #834: on resume the AudioStream is a fresh object; rebind.
                if (state == Call.State.StreamsRunning) {
                    micReopen.finish(key) // also when the other side refused the hold (#1564)
                    tapRunningKeys.add(key)
                    tapBridge?.setPaused(key, false)
                }
                bindTap(key, call)
                // Issue #50: connected state is distinct from confirmed
                // protection. The encryption verdict runs FIRST; only a
                // Forward may publish first-connect or confirm a resume.
                // On Hold the once-token (connectedKeys) is not burned — a
                // later settled Forward fires the connect. On Terminate a
                // deferred hangup is already posted; nothing is published.
                // Connected is pre-settlement (params may lag);
                // StreamsRunning is the settled observation.
                val forwarded = emitEncryptionState(
                    key, call, settled = state == Call.State.StreamsRunning
                )
                // #1102: answered marking independent of the Forward
                // verdict — a BYE inside the encryption-settle window
                // (Forward held) must still count as answered.
                q850AnsweredKeys.add(key)
                if (forwarded) {
                    if (connectedKeys.add(key)) {
                        val badge = connectedBadge(call)
                        log("SIP connected ($badge)")
                        listener.onCallConnected(key, badge)
                    } else {
                        if (remoteHeldKeys.remove(key)) listener.onRemoteHoldChanged(key, false)
                        if (localPauseMarker.onStreamsRunning(key)) listener.onSipLocalHoldChanged(key, false)
                    }
                }
                emitVideoState(key, call, incomingVideoOffer = false)
                // Issue #532: settled StreamsRunning is the verdict on a
                // pending video-upgrade re-INVITE. Video params on = the
                // upgrade landed; off = rejected (488 class) — surface it
                // instead of the old silent no-op. Audio call unaffected.
                // Video on is not yet proof while the watch is still waiting
                // for the peer's video; a peer that only receives sends none.
                if (state == Call.State.StreamsRunning && key in pendingVideoUpgradeKeys) {
                    val params = call.currentParams
                    val videoOn = params?.isVideoEnabled == true
                    val awaitsRemote = videoOn &&
                        (videoUpgradeWatch.isWatching(key) || videoUpgradeWatchAccept.isWatching(key)) &&
                        params?.videoDirection != MediaDirection.SendOnly
                    if (!awaitsRemote) {
                        pendingVideoUpgradeKeys.remove(key)
                        cancelVideoUpgradeWatch(key)
                        if (!videoOn) {
                            refuseVideoUpgrade(key, call, endReasonText(call, "video upgrade rejected"))
                        }
                    }
                }
                // #845: a settled stream is where early-media/ringback restarts
                // can leave the file input unattached; re-assert it once.
                if (state == Call.State.StreamsRunning) {
                    labAudioResync(key)
                    publishVideoNotice(key, call)
                    if (videoStatsLogKeys.add(key)) scheduleVideoStatsLog(key)
                    armKeyFrameRequests(call)
                    probeVideoFrames(key)
                }
            }

            Call.State.EarlyUpdatedByRemote -> {
                val key = keyOf(call) ?: return
                // #50 early media: the far end updated the call while it is
                // not yet answered (SIP UPDATE in early dialog) and can push
                // early media with it - re-read the negotiated encryption.
                reportEarlyMediaEncryption(key, call)
            }

            Call.State.UpdatedByRemote -> {
                val key = keyOf(call) ?: return
                cancelVideoPromptTimer(key)
                val remoteWantsVideo = call.remoteParams?.isVideoEnabled == true
                val localHasVideo = call.currentParams?.isVideoEnabled == true
                // Issue #750 Part B follow-up (G4): the account's Video switch
                // verdict for this call's account. Off = video is refused on
                // every later update: the video stream goes out with params
                // video off, the update itself is answered, audio carries on.
                val accountId = incomingPins[key]?.first
                    ?: runCatching { call.params?.account?.let(::accountIdOf) }.getOrNull()
                val switchOff = accountId?.let { accountMeta[it]?.videoEnabled == false } ?: false
                when {
                    remoteWantsVideo && !localHasVideo && !switchOff -> {
                        runCatching { call.deferUpdate() }
                        log("Remote peer requested video upgrade")
                        refusedVideoPackets.remove(key)
                        emitVideoState(key, call, incomingVideoOffer = true)
                        // #595 B side: the prompt expires on its own, before the
                        // asking side gives up, so nobody waits on a dead offer.
                        armVideoPromptExpiry(key)
                    }
                    switchOff && (remoteWantsVideo || localHasVideo) -> {
                        // G4: switch off - never accept this update with video.
                        // Refuse the video stream (params video off) so the
                        // re-INVITE is answered stream-level and audio keeps
                        // negotiating against the offer.
                        val params = runCatching { core.createCallParams(call) }.getOrNull()
                        if (params != null) {
                            runCatching {
                                // Issue #50: re-pin the mandatory mode on renegotiation.
                                requiredByKey[key]?.let { params.mediaEncryption = toLinphoneEncryption(it) }
                                params.isVideoEnabled = false
                                params.videoDirection = MediaDirection.Inactive
                                call.isCameraEnabled = false
                                call.acceptUpdate(params)
                            }
                        } else {
                            runCatching { call.acceptUpdate(null) }
                        }
                        emitEncryptionState(key, call, settled = true)
                        emitVideoState(key, call, incomingVideoOffer = false)
                        bindTap(key, call)
                    }
                    else -> {
                        // Accept Asterisk/PBX mid-call codec renegotiation (e.g. G722 -> PCMA) or media updates
                        runCatching { call.acceptUpdate(null) }
                        // Issue #50: a renegotiation is a fresh encryption
                        // observation; a downgrade here terminates (deferred)
                        // instead of waiting for a later StreamsRunning.
                        emitEncryptionState(key, call, settled = true)
                        emitVideoState(key, call, incomingVideoOffer = false)
                        // #834 K6: the update can recreate the audio stream/filter.
                        bindTap(key, call)
                    }
                }
            }

            Call.State.Paused -> {
                // Local pause confirmed by the core. Remote pause is a
                // different state (PausedByRemote) and stays remote-only.
                val key = keyOf(call) ?: return
                // #834: the AudioStream is stopped (and recreated) on hold.
                tapRunningKeys.remove(key)
                tapBridge?.unbind(key)
                // #819: the stream is stopped on hold and recreated on
                // resume, so unarm now. Native unarm only clears its armed
                // registry (the callback then self-drops); it never calls
                // into a possibly-destroyed decoder filter.
                unarmKeyFrameRequests(call)
                localPauseMarker.onPausedConfirmed(key)
                if (micReopen.isRunning(key)) {
                    micReopen.onPaused(key) // #1564
                } else {
                    listener.onSipLocalHoldChanged(key, true)
                }
            }

            Call.State.PausedByRemote -> {
                val key = keyOf(call) ?: return
                remoteHeldKeys.add(key)
                // #834: media is not expected while the peer holds.
                tapBridge?.setPaused(key, true)
                listener.onRemoteHoldChanged(key, true)
            }

            Call.State.End, Call.State.Error -> {
                val key = keyOf(call) ?: return
                unbindTap(key)
                // #819: unarm at call end (registry-clear only; see Paused).
                unarmKeyFrameRequests(call)
                // Issue #1102: a Q.850-Reason-derived code on an answered,
                // remotely ended call renders as the plain hangup text, not
                // as a peer final SIP response prefix.
                val reason = endReasonText(
                    call, message,
                    suppressSipPrefix = q850ReasonPrefixSuppressed(key, call, state)
                )
                // Issue #532: an Error resolving a pending video upgrade is
                // reported as an upgrade rejection too (reason surfacing);
                // the pre-existing end handling below is unchanged.
                if (pendingVideoUpgradeKeys.remove(key) && key in connectedKeys) {
                    listener.onSipVideoUpgradeRejected(key, reason)
                }
                // #595 case 8: the peer hung up while our video prompt was
                // open; clear the offer so the screen does not keep it ~25 s.
                emitVideoState(key, call, incomingVideoOffer = false)
                finishCall(key, reason)
            }

            Call.State.Released -> {
                storedKeyOf(call)?.let { key ->
                    unbindTap(key)
                    // #819: unarm at call end (registry-clear only; see Paused).
                    unarmKeyFrameRequests(call)
                    // #595 case 8: clear the offer on the released path too.
                    emitVideoState(key, call, incomingVideoOffer = false)
                    // #532: a bare Released used to collapse to the generic
                    // message and lose the final response. errorInfo is
                    // still on the call here, so keep the code+phrase.
                    // Issue #1102: same Q.850-Reason suppression as End.
                    if (!endedKeys.contains(key)) {
                        finishCall(
                            key,
                            endReasonText(
                                call, message,
                                suppressSipPrefix = q850ReasonPrefixSuppressed(key, call, Call.State.Released)
                            )
                        )
                    }
                    calls.remove(key)
                    callAccountByKey.remove(key)
                    endedKeys.remove(key)
                }
            }

            else -> Unit
        }
    }

    /**
     * Issue #532: terminal reason text for [call]. liblinphone's
     * `Call.errorInfo` carries the SIP final response (protocol code +
     * phrase) on End/Error and is still populated on a bare Released, so
     * both paths keep the code instead of collapsing to [fallback].
     * Availability is honest: ErrorInfo exposes no SIP `Server` header, so
     * the server stays absent app-side.
     *
     * Issue #1102: [suppressSipPrefix] is true exactly when the errorInfo
     * code was derived from a BYE/CANCEL `Reason: Q.850;...` header instead
     * of a SIP final response (see [q850ReasonPrefixSuppressed]); the
     * Q.850 cause is not a SIP status code, so the prefix must not render.
     */
    private fun endReasonText(call: Call, fallback: String, suppressSipPrefix: Boolean = false): String {
        val info = runCatching { call.errorInfo }.getOrNull()
        return callEndReasonText(
            info?.protocolCode ?: 0,
            info?.phrase.orEmpty(),
            fallback,
            suppressSipPrefix = suppressSipPrefix
        )
    }

    /**
     * Issue #1102: true when [call]'s terminal errorInfo carries a code that
     * liblinphone derived from a `Reason: Q.850;...` header (protocol Q.850,
     * no primary SIP final response) inside the peer-final-response class
     * 300..699 - liblinphone maps cause 0 to protocolCode 400 there, and
     * downstream would read the rendered "SIP <code>" prefix as a peer
     * final SIP response. The verdict itself is the pure
     * [q850SipPrefixSuppressed]; answered-ness reads [q850AnsweredKeys]
     * (marked at Connected/StreamsRunning independent of the encryption
     * Forward, so a BYE inside the settle window still counts). A
     * Q.850-derived code is never a peer final response whoever hung up
     * first, so locally-ended keys deliberately do not gate here —
     * genuine SIP finals racing our hangup keep their prefix via the
     * protocol check.
     */
    private fun q850ReasonPrefixSuppressed(key: String, call: Call, state: Call.State): Boolean {
        val info = runCatching { call.errorInfo }.getOrNull() ?: return false
        val code = runCatching { info.protocolCode }.getOrNull() ?: return false
        return q850SipPrefixSuppressed(
            protocol = runCatching { info.protocol }.getOrNull(),
            protocolCode = code,
            answered = key in q850AnsweredKeys,
            isErrorState = state == Call.State.Error
        )
    }

    private fun finishCall(key: String, reason: String) {
        emergencyByKey.remove(key)
        unbindTap(key)
        q850AnsweredKeys.remove(key)
        earlyMediaEncryption.forget(key)
        cancelEncryptionHold(key)
        cancelBluetoothRetry(key)
        releaseLocalPlayback(key, "call ended")
        // #831: the SDK stops the streams before it reports the end. Inside the
        // rebuild window that skipped its stopBluetoothSco(), so do it here.
        // A hold inside the window skips it too, so the last call always does this.
        val lastCall = calls.keys.none { it != key && it !in endedKeys }
        if (if (lastCall) playerRebuildKey != null else playerRebuildKey == key && cancelPlayerRebuild()) {
            cancelPlayerRebuild()
            MediastreamerAndroidContext.stopBluetooth()
            playerRebuildKey = null
        }
        if (lastCall) clearSelectedCommDevice()
        // #845: restore the soundcard path before the end is published, so a
        // following call in the same process starts with normal audio.
        labAudioEnd(key)
        if (playerMovedOffBluetoothKey == key) playerMovedOffBluetoothKey = null
        if (bluetoothLinkWait.pendingKey == key) bluetoothLinkWait.cancel()
        bluetoothCycleByKey.remove(key)
        captureProbeArmedKeys.remove(key)
        captureProbeRanKeys.remove(key)
        bluetoothDeadCommReapplyBookkeeping.resetEpisode(key)
        // #595 B side: no prompt timer outlives the call.
        cancelVideoPromptTimer(key)
        cancelVideoUpgradeWatch(key)
        if (!endedKeys.add(key)) return
        detachCallListener(key)
        callSocksTurnBindingByKey.remove(key)
        requiredByKey.remove(key)
        relayRequiredByKey.remove(key)
        relayFirstNonRelayAtMsByKey.remove(key)
        connectedKeys.remove(key)
        q850AnsweredKeys.remove(key)
        pendingVideoUpgradeKeys.remove(key) // #532
        pendingVideoNotices.remove(key)
        offeredVideoKeys.remove(key)
        invitedWithVideoKeys.remove(key)
        videoRunningSinceMs.remove(key)
        if (lastCall) videoCodecs.forget()
        cancelVideoUpgradeWatch(key)
        refusedVideoPackets.remove(key)
        videoFrameProbes.remove(key)
        videoReceivedSizes.remove(key)
        // #819: far-end RTCP report age bookkeeping dies with the call.
        farReportAge.forget("$key/audio")
        farReportAge.forget("$key/video")
        remoteHeldKeys.remove(key)
        localPauseMarker.onCallEnded(key)
        micReopen.finish(key)
        incomingPins.remove(key)
        // Best-effort: never let a live recording outlive its call (issue #60 S2 staging).
        val endingCall = calls[key]
        if (endingCall != null && runCatching { endingCall.isRecording }.getOrDefault(false)) {
            runCatching { endingCall.stopRecording() }
                .exceptionOrNull()
                ?.let { log("Recording stop failed: ${it.javaClass.simpleName}") }
        }
        log("SIP ended")
        listener.onCallEnded(key, reason)
    }

    private fun keyOf(call: Call): String? = storedKeyOf(call)?.takeUnless { it in endedKeys }

    private fun sameEndpointMatch(stored: Call, event: Call): Boolean {
        val remote = event.remoteAddressAsString
        return !remote.isNullOrBlank() && stored.dir == event.dir &&
            stored.remoteAddressAsString == remote
    }

    private fun storedKeyOf(call: Call): String? = runCatching {
        calls.resolveCall(
            event = call,
            pointer = { it.nativePointer },
            dialog = { it.callLog?.callId },
            sameEndpoint = ::sameEndpointMatch
        )
    }.getOrNull()

    /** #1371: account a suppressed incoming INVITE belongs to, or null. */
    private fun resolveIncomingAccountId(call: Call): String? {
        val exactAccount = runCatching { call.params?.account }.getOrNull()
        val exactId = exactAccount?.let { accountIdOf(it) }
        val to = call.toAddress
        val entries = accountMeta.entries.map { (id, meta) ->
            IncomingAccountBinder.Entry(
                accountId = id,
                username = meta.cleanUser,
                domain = meta.domain.trim()
            )
        }
        return when (val resolved = IncomingAccountBinder.resolve(
            exactId = exactId,
            toUser = to?.username,
            toDomain = to?.domain,
            accounts = entries
        )) {
            is IncomingAccountBinder.Result.Exact -> resolved.accountId
            else -> null
        }
    }

    private fun accountIdOf(account: Account): String? {
        // Strict reference equality so removed/stale Account objects finishing unregister
        // never overwrite registration state or trigger recovery loops on the active Account.
        return accounts.entries.firstOrNull { it.value === account }?.key
    }

    private fun typesOf(route: AudioRoute): Set<AudioDeviceKind> = SipAudioDevicePolicy.outputTypes(route)

    /**
     * Maps Linphone SDK device types to policy kinds. Total over [AudioDevice.Type] via
     * the final else -> UNKNOWN so unknown/future SDK types are refused (same as today).
     * Only types referenced by existing policy behavior are mapped explicitly.
     */
    private fun toAudioDeviceKind(type: AudioDevice.Type): AudioDeviceKind = when (type) {
        AudioDevice.Type.Earpiece -> AudioDeviceKind.EARPIECE
        AudioDevice.Type.Speaker -> AudioDeviceKind.SPEAKER
        AudioDevice.Type.Bluetooth -> AudioDeviceKind.BLUETOOTH
        AudioDevice.Type.Headset -> AudioDeviceKind.WIRED_HEADSET
        AudioDevice.Type.Headphones -> AudioDeviceKind.WIRED_HEADPHONES
        AudioDevice.Type.Microphone -> AudioDeviceKind.MICROPHONE
        else -> AudioDeviceKind.UNKNOWN
    }

    /**
     * Maps policy kinds to Linphone SDK device types. Total over [AudioDeviceKind];
     * UNKNOWN (and kinds with no dedicated SDK type in this codebase) return null,
     * which matches no device and preserves the existing refusal behavior.
     */
    private fun toAudioDeviceType(kind: AudioDeviceKind): AudioDevice.Type? = when (kind) {
        AudioDeviceKind.EARPIECE -> AudioDevice.Type.Earpiece
        AudioDeviceKind.SPEAKER -> AudioDevice.Type.Speaker
        AudioDeviceKind.BLUETOOTH -> AudioDevice.Type.Bluetooth
        AudioDeviceKind.WIRED_HEADSET -> AudioDevice.Type.Headset
        AudioDeviceKind.WIRED_HEADPHONES -> AudioDevice.Type.Headphones
        AudioDeviceKind.MICROPHONE -> AudioDevice.Type.Microphone
        AudioDeviceKind.BLUETOOTH_A2DP -> null
        AudioDeviceKind.BLUETOOTH_SCO -> null
        AudioDeviceKind.USB -> null
        AudioDeviceKind.UNKNOWN -> null
    }

    // Descriptor rendering. Emission rules preserved from the old heuristic:
    // the port is omitted when it equals the transport default, and the
    // transport parameter is always emitted exactly once (the descriptor
    // rejects stored ';' parameters, so no duplicate can be produced).
    private fun serverUriOf(spec: SignalingRoute.Spec): String {
        val transport = when (spec.transport) {
            SipTransport.UDP -> "udp"
            SipTransport.TCP -> "tcp"
            SipTransport.TLS -> "tls"
        }
        val portSuffix = spec.routePort
            ?.takeIf { it != spec.transport.defaultPort }
            ?.let { ":$it" }
            .orEmpty()
        return "sip:${spec.routeHostBracketed}$portSuffix;transport=$transport"
    }

    private fun targetUriOf(target: String, domain: String): String? =
        resolvedTargetOf(target, domain)?.uri

    private fun resolvedTargetOf(target: String, domain: String): SipTarget.Result.Resolved? =
        when (val resolved = SipTarget.resolve(target, domain)) {
            is SipTarget.Result.Resolved -> resolved
            is SipTarget.Result.Invalid -> {
                log("Invalid SIP target")
                null
            }
        }

    private fun isLocalAddress(host: String): Boolean {
        val h = host.trim().lowercase()
        return h == "localhost" ||
            h.endsWith(".local") ||
            h.endsWith(".lan") ||
            h.startsWith("10.") ||
            h.startsWith("192.168.") ||
            h.startsWith("127.") ||
            Regex("""^172\.(1[6-9]|2\d|3[01])\.""").containsMatchIn(h)
    }

    // ------------------------------------------------------------------
    // #834: native PCM tap (Linphone engine)
    // ------------------------------------------------------------------

    override fun setPcmTapEnabled(enabled: Boolean) {
        val current = tapBridge != null
        if (enabled == current) return
        if (!enabled) {
            tapUnavailableLogged = false
            val bridge = tapBridge ?: return
            bridge.disable()
            tapBridge = null
            // K19: keep tapSinks/tapRunningKeys. The native bindings are gone
            // with disable(), but the calls are still live: a re-enable must
            // replay them (clearing here made the replay loop below dead).
            log("tap disabled engine=linphone category=tap")
            return
        }
        val bridge = LinphoneTapBridge.create(core.nativePointer, logger = ::log)
        if (bridge == null) {
            // No native tap in this build (or registration refused): the
            // stock echo canceller stays exactly as it is.
            if (!tapUnavailableLogged) {
                tapUnavailableLogged = true
                log("tap unavailable engine=linphone category=tap")
            }
            return
        }
        tapBridge = bridge
        bridge.enable()
        // K19: a mid-call re-enable must replay the sinks that are still
        // attached, or native frames would be bound to nobody.
        for ((key, sink) in tapSinks) {
            bridge.attachSink(key, sink)
            calls[key]?.let { call -> if (key in tapRunningKeys) bindTap(key, call) }
        }
        // Device fact for the acceptance record: with a builtin (hardware)
        // echo canceller the SDK may destroy the software EC slot at stream
        // start unless a software EC is forced.
        log("tap enabled engine=linphone builtinEc=${runCatching { core.hasBuiltinEchoCanceller() }.getOrDefault(false)} category=tap")
    }

    override fun setPcmTapSink(callKey: String, sink: PcmTapSink?) {
        if (sink == null) {
            tapSinks.remove(callKey)
            tapBridge?.unbind(callKey)
            tapBridge?.detachSink(callKey)
            return
        }
        tapSinks[callKey] = sink
        tapBridge?.attachSink(callKey, sink)
        // The sink may attach after StreamsRunning (pipeline starts on
        // Connected): bind now when the stream is already running.
        val call = calls[callKey]
        if (call != null && callKey in tapRunningKeys) bindTap(callKey, call)
    }

    private fun bindTap(key: String, call: Call) {
        val bridge = tapBridge ?: return
        if (!tapSinks.containsKey(key)) return
        // K6: never skip on a cached callKey binding - the SDK recreates the
        // AudioStream (and our filter instance) on stream recreation, and the
        // native bind is idempotent for the same live filter.
        val slot = bridge.bind(call.nativePointer, key)
        if (slot >= 0) {
            log("tap bound engine=linphone category=tap")
        } else {
            log("tap not bound engine=linphone reason=${tapReason(slot)} category=tap")
        }
    }

    private fun unbindTap(key: String) {
        tapRunningKeys.remove(key)
        tapBridge?.unbind(key)
    }

    private fun tapReason(code: Int): String = when (code) {
        -1 -> "no-stream"
        -2 -> "no-ec-slot"
        -3 -> "not-tap"
        -4 -> "slot"
        -5 -> "abi"
        -6 -> "not-running"
        -7 -> "no-splice"
        else -> "unknown"
    }

    private fun log(line: String) {
        if (debugBuild) Log.i(TAG, line)
        listener.onSipLog(line)
    }

    companion object {
        private const val TAG = "EvenStevenSip"
        private const val ENCRYPTION_SETTLE_GRACE_MS = 3_000L
        // #1371: bounded dedupe for pre-notify refused Call-IDs.
        private const val EARLY_REFUSED_CALL_ID_CAP = 64
        // #1449: own outgoing texts kept briefly for reflected-copy matching.
        private const val OUTGOING_TEXT_LEDGER_CAP = 96
        /** A week: the SDK has no documented "off" value for its no-RTP limits. */
        private const val NO_SILENCE_HANGUP_SEC = 604_800
        // #831 D5: settle time before the debug capture probe reads the mic, so
        // it starts after the SDK's own capture stream is up (StreamsRunning).
        private const val CAPTURE_PROBE_SETTLE_MS = 2_000L
        // Issue #4: bounded settle after the recording re-INVITE before the SDK
        // start call attaches the recorder to the renegotiated streams.
        private const val RECORDING_SETTLE_MAX_MS = 2_000L
        private const val RECORDING_SETTLE_POLL_MS = 25L
        private const val VIDEO_STATS_LOG_INTERVAL_MS = 5_000L
        // Issue #1372: bound the window between deleting a line locally and
        // dropping its native liblinphone Account. refreshRegister() queues a
        // REGISTER with Expires: 0 (RFC 3261 10.2.2 sign-off); if the stack
        // does not emit it within this bounded window, the native account is
        // dropped anyway and the local delete is already complete.
        private const val UNREGISTER_SIGNOFF_TIMEOUT_MS = 2000L
        // Issue #1372 follow-up: how many times a 401 challenge for the
        // deleted line's sign-off may re-arm the bounded window while the
        // stack repeats the REGISTER with credentials. Bounded retries: a
        // server that keeps refusing cannot extend retention forever, and the
        // retained login context (AuthInfo) is dropped with the finalize.
        private const val SIGN_OFF_AUTH_EXTENSIONS_MAX = 3

        // Linphone's default video definition (VGA); a codec must support it.
        private const val VIDEO_WIDTH = 640
        private const val VIDEO_HEIGHT = 480
        // Issue #755: the recovery ladder moved to TransportLivenessPolicy
        // .REREGISTER_BACKOFF_MS (same 3/6/12/20/30s values) and the fast
        // attempt count to .REREGISTER_FAST_ATTEMPTS (6) — one source for
        // both engines, never a second parallel table. Attempts after 6
        // keep retrying at the capped 30s interval instead of stop\
        // ping the ladder: a never-registered account has no keepalive
        // anchor, so stopping would strand it until the user acts.
    }
}

/**
 * Linphone identity URI from the descriptor (issue #51): the logical
 * identity host only — scheme prefix and embedded port from the stored
 * domain are dropped, IPv6 literals are bracketed. Pure so the rendering
 * is table-testable without a liblinphone Core.
 */
internal fun linphoneIdentityUri(user: String, spec: SignalingRoute.Spec): String =
    "sip:$user@${spec.identityHostBracketed}"

/**
 * Account a received SIP MESSAGE belongs to (#14): exact user+domain match,
 * else user-only match, else null — never an unrelated first account.
 * Pure so the resolution is table-testable without a liblinphone Core.
 */
internal fun linphoneMessageAccountId(
    accounts: Map<String, SipAccount>,
    localUser: String?,
    localDomain: String?,
): String? =
    accounts.entries.firstOrNull {
        it.value.cleanUser == localUser && it.value.domain.trim().equals(localDomain, ignoreCase = true)
    }?.key ?: accounts.entries.firstOrNull { it.value.cleanUser == localUser }?.key

/**
 * Issue #49: the INVITE-time identity/policy snapshot. [meta] is the captured
 * account used for the enforcement pins (not a fresh repository read), so the
 * audio-only-provider verdict is pinned with the displayed identity and
 * cannot be flipped by an account edit while the call rings. [mediaEncryption]
 * is the already-pinned desired mode. accountMeta only holds enabled, synced
 * accounts, hence enabledAtPin is true. Pure so the construction is testable
 * without a liblinphone Core.
 */
internal fun incomingAccountSnapshot(
    meta: SipAccount,
    mediaEncryption: SipMediaEncryption,
): IncomingAccountSnapshot = IncomingAccountSnapshot(
    lineLabel = meta.effectiveLabel,
    transportLabel = meta.transport.label,
    mediaEncryption = mediaEncryption,
    enabledAtPin = true,
    audioOnlyProvider = AudioOnlyProviderPolicy.isAudioOnlyProviderDomain(meta.domain),
    // Issue #750 Part B: pin the account's video permission with the snapshot.
    videoEnabled = meta.videoEnabled,
)

/**
 * Issue #532: terminal reason text from liblinphone's final response pieces.
 * Keeps the existing "SIP <code> <phrase>" rendering and falls back to the
 * core's plain message when no code/phrase is available (e.g. a normal
 * remote hangup). Pure so the mapping is table-testable without a Core.
 * The SIP `Server` header is not part of ErrorInfo and cannot be added here.
 *
 * Issue #1102: [suppressSipPrefix] drops the "SIP <code>" prefix so a code
 * that liblinphone derived from a BYE/CANCEL `Reason: Q.850;...` header
 * (sal_error_info_set maps cause 0 -> protocolCode 400) can no longer
 * masquerade as a peer final SIP response for a normal remote hangup. The
 * phrase/message fallback is exactly the plain path's: phrase when non-blank,
 * else [message], no prefix, no invented text.
 */
internal fun callEndReasonText(
    code: Int,
    phrase: String,
    message: String,
    suppressSipPrefix: Boolean = false,
): String =
    buildString {
        if (code > 0 && !suppressSipPrefix) append("SIP $code ")
        append(phrase.ifBlank { message })
    }.trim()

/**
 * Issue #1102: pure suppression verdict for a terminal errorInfo whose
 * code liblinphone derived from a `Reason: Q.850;...` header (BYE/CANCEL
 * on an answered call) instead of a SIP final response. Suppressed only
 * when ALL hold: the call was answered, not the Error state
 * (transport/media failure ends keep today's rendering), the protocol
 * is Q.850 (case-insensitive — genuine SIP finals carry protocol
 * "SIP"), and the derived code sits in the peer-final-response class
 * 300..699 that downstream would otherwise read as a failed call.
 * Locally-ended keys deliberately do not gate: a Q.850-derived code is
 * never a peer final response, whoever hung up first.
 */
internal fun q850SipPrefixSuppressed(
    protocol: String?,
    protocolCode: Int,
    answered: Boolean,
    isErrorState: Boolean
): Boolean = !isErrorState && answered &&
    protocol?.equals("Q.850", ignoreCase = true) == true &&
    protocolCode in 300..699

/**
 * Issue #365: registration-failure detail published in AccountStatus. Keeps
 * the existing "SIP <code> <phrase>" rendering and appends the remedy only
 * when a direct account (no relay active, none requested) fails with io/503
 * while the embedded Tailscale node is RUNNING. Pure so the mapping is
 * table-testable without a liblinphone Core.
 */
internal fun registrationFailureDetail(
    code: Int,
    phrase: String,
    message: String,
    relayActive: Boolean,
    relayRequested: Boolean,
    embeddedTailscaleRunning: Boolean,
    stickyCode: Int = 0
): String {
    // Issue #492 follow-up: a refresh that carries no SIP code still shows the
    // sticky failure instead of the generic text. stickyCode = 0 keeps every
    // other caller's rendering unchanged.
    val sticky = code == 0 && stickyCode >= 400
    val effectiveCode = if (sticky) stickyCode else code
    val base = buildString {
        if (effectiveCode > 0) append("SIP $effectiveCode ")
        append(
            (if (sticky) "" else phrase)
                .ifBlank { message }
                .ifBlank { if (sticky) "" else "Registration failed" }
        )
    }.trim()
    val ioLike = effectiveCode == 503 || "$phrase $message".lowercase().contains("io error")
    return if (ioLike && !relayActive && !relayRequested && embeddedTailscaleRunning) {
        "$base (Enable Route via built-in Tailscale for this account)"
    } else {
        base
    }
}

/**
 * Issue #492: per-account registration evidence. [registered] is historical
 * (set by a successful Ok and kept through later failures so a healthy
 * background refresh can stay online); [lastErrorCode] is the last SIP
 * failure since that success and gates `Refreshing` until a real success
 * resets it. [failedSinceOk] is sticky for ANY Failed callback since the last
 * Ok - a transport failure or captive portal can report Failed with no SIP
 * code (code 0), which must still block `Refreshing` from re-affirming
 * REGISTERED. Pure, table-testable.
 */
internal data class RegistrationEvidence(
    val registered: Boolean = false,
    val lastErrorCode: Int = 0,
    val failedSinceOk: Boolean = false,
) {
    /** Evidence after one liblinphone callback; never clears a failure without an Ok. */
    fun after(stateName: String, code: Int): RegistrationEvidence = when (stateName) {
        "Ok" -> RegistrationEvidence(registered = true)
        "Failed" -> copy(
            failedSinceOk = true,
            lastErrorCode = if (code >= 400) code else lastErrorCode,
        )
        // A failed refresh carries the same error as a Failed callback.
        "Refreshing" -> copy(lastErrorCode = if (code >= 400) code else lastErrorCode)
        // Explicit teardown: the next Refreshing must not reuse old success.
        "Cleared", "None" -> RegistrationEvidence()
        else -> this
    }
}

/**
 * Issue #492: registration state for a Linphone `Refreshing` callback.
 * Refreshing only proves a re-registration attempt is running. An
 * account stays REGISTERED through a background refresh only when it
 * has previously reached Ok AND neither this callback nor the last
 * failure carries an error (code < 400) AND no Failed callback happened
 * since that Ok; a failed refresh is ERROR, a first-ever refresh is still
 * REGISTERING - never a false REGISTERED. Pure, table-testable.
 */
internal fun refreshingRegistrationState(
    code: Int,
    previouslyRegistered: Boolean,
    lastErrorCode: Int = 0,
    failedSinceOk: Boolean = false,
): RegistrationState = when {
    code >= 400 || lastErrorCode >= 400 || failedSinceOk -> RegistrationState.ERROR
    previouslyRegistered -> RegistrationState.REGISTERED
    else -> RegistrationState.REGISTERING
}

/**
 * Issue #755: what one keepalive tick must do for one account. Pure,
 * table-testable. [probe] = issue refreshRegister() on the existing
 * transport (REGISTER doubles as keepalive and as the end-to-end liveness
 * proof). [reportDead] = publish the honest dead-transport state. The
 * [deadAlreadyReported] and [coreStateIsOk] gates live in
 * [linphoneKeepaliveTickAction] itself.
 */
internal data class LinphoneKeepaliveTickAction(
    val probe: Boolean,
    val reportDead: Boolean,
)

/**
 * Issue #755/#866: per-account keepalive-tick verdict for [LinphoneEngine],
 * on top of the shared [TransportLivenessPolicy]. Only established accounts
 * (a successful registration observed, [lastSuccessfulTrafficMs] > 0) are
 * probed: the initial registration and its Failed-driven recovery stay owned
 * by the existing paths and are never doubled here. [coreStateIsOk] is the
 * account's current liblinphone registration state (Ok = the core still
 * believes it is registered). [deadAlreadyReported] suppresses duplicate
 * honest-state publishes within one dead episode (only an establishing Ok
 * clears it in the engine — checker E1 follow-up).
 *
 * #866 rule: AGE ALONE IS NEVER PROOF OF A BROKEN FLOW, so it only ever
 * schedules a probe; DEAD is published only for an explicit failure, here an
 * unanswered probe: [probeInFlightUptimeMs] older than
 * [TransportLivenessPolicy.PROBE_TIMEOUT_MS] on the uptime clock
 * ([nowUptimeMs]). The probe window deliberately uses uptimeMillis, not the
 * elapsedRealtime age: the tick is Handler.postDelayed (uptime-based) and
 * freezes in CPU deep sleep while elapsedRealtime keeps running, so an
 * age-based verdict fired after sleep although nothing had failed (S20:
 * 65-75 s ages, then a successful re-register 0.6-1.7 s later; healthy idle
 * ages measured 55-58 s against the 60 s threshold, PBX source port
 * constant). Uptime does not run during sleep, so sleep cannot age a probe.
 *
 * Standards, at the rule:
 * - RFC 5626 §4.4: "Keep-alives are used for refreshing NAT/firewall
 *   bindings and detecting flow failure" and "If a flow with a registration
 *   has failed, the UA follows the procedures in Section 4.2 to form a new
 *   flow to replace the failed one." Flow failure is a DETECTED failure.
 * - RFC 5626 §5 defines the double-CRLF keep-alive and the single-CRLF pong
 *   as that detection. The app cannot easily send raw CRLF through the
 *   Linphone stack, so the end-to-end REGISTER transaction is the proof
 *   available natively here (a REGISTER on the existing flow doubles as
 *   keepalive, as [TransportLivenessPolicy] documents).
 * - RFC 3261 §10.2.4: "Each UA is responsible for refreshing the bindings
 *   that it has previously established" and "The UA then issues a REGISTER
 *   request for each of its bindings before the expiration interval has
 *   elapsed" - a stale age is a refresh obligation, not a dead verdict.
 * - RFC 3261 §17.1.2.2: a non-INVITE transaction that has not completed
 *   after Timer F (32 s) has failed; that is the timeout this rule waits out.
 */
internal fun linphoneKeepaliveTickAction(
    lastSuccessfulTrafficMs: Long,
    nowMs: Long,
    nowUptimeMs: Long = 0L,
    coreStateIsOk: Boolean,
    deadAlreadyReported: Boolean,
    recoveryPending: Boolean = false,
    probeInFlightUptimeMs: Long = 0L,
    failure: TransportLivenessPolicy.TransportFailure? = null,
): LinphoneKeepaliveTickAction {
    if (lastSuccessfulTrafficMs <= 0L) {
        return LinphoneKeepaliveTickAction(probe = false, reportDead = false)
    }
    val probeDue = TransportLivenessPolicy.keepaliveDue(lastSuccessfulTrafficMs, nowMs)
    val probeTimedOut = probeInFlightUptimeMs > 0L &&
        nowUptimeMs - probeInFlightUptimeMs >= TransportLivenessPolicy.PROBE_TIMEOUT_MS
    return LinphoneKeepaliveTickAction(
        // One probe at a time; after a timeout the next probe is due again.
        probe = !recoveryPending && probeDue && (probeInFlightUptimeMs <= 0L || probeTimedOut),
        // Issue #755 acceptance 2: an explicit transport failure (failed
        // write/transaction without a SIP answer, sticky until Ok) forces the
        // dead verdict at any traffic recency — never Online OK for a
        // transport known dead. A refused send with a SIP answer (provider
        // refusal) never sets it.
        reportDead = (probeTimedOut || failure != null) && coreStateIsOk && !deadAlreadyReported,
    )
}

/**
 * Next self-armed rung after the fast ladder (issue #866, Refs #755):
 * non-null only when the attempt is past
 * [TransportLivenessPolicy.REREGISTER_FAST_ATTEMPTS], the account still
 * exists and the core has not reached Ok. The returned [nextAttempt] walks
 * the same [TransportLivenessPolicy.reregisterDelayMs] table, which is
 * capped at its last value, so retries continue forever at the cap; each
 * rung carries exactly one [logLine]. Pure, table-testable.
 */
internal data class LinphoneCappedRetry(val nextAttempt: Int, val logLine: String)

internal fun linphoneCappedRetry(
    attempt: Int,
    code: Int,
    accountPresent: Boolean,
    coreStateIsOk: Boolean,
    jitterMs: Long = 0L,
): LinphoneCappedRetry? {
    if (attempt <= TransportLivenessPolicy.REREGISTER_FAST_ATTEMPTS) return null
    if (!accountPresent || coreStateIsOk) return null
    // Clamped so the counter can never wrap into the immediate first rung.
    val next = attempt.coerceAtMost(Int.MAX_VALUE - 1) + 1
    return LinphoneCappedRetry(next, linphoneRecoveryLogLine(code, next, jitterMs))
}

/**
 * Deterministic per-account spread for capped rungs (RFC 5626 §4.4
 * randomizes keep-alive intervals): stable across processes because
 * String.hashCode is, bounded by [TransportLivenessPolicy.REREGISTER_JITTER_MS].
 * Pure, table-testable.
 */
internal fun linphoneRecoveryJitterMs(accountId: String): Long =
    (accountId.hashCode().toLong() and 0x7fffffffL) % TransportLivenessPolicy.REREGISTER_JITTER_MS

/**
 * Rebind repair cadence for the perpetual retry chain: every fast rung
 * (historical behavior), then one every [CAPPED_REBIND_EVERY] capped rungs
 * (~5 min at the 30 s cap). Never every rung: a relay rebind per 30 s is a
 * teardown loop, not a retry. Pure, table-testable.
 */
internal const val CAPPED_REBIND_EVERY = 10

internal fun linphoneShouldRebind(attempt: Int): Boolean =
    attempt <= TransportLivenessPolicy.REREGISTER_FAST_ATTEMPTS || attempt % CAPPED_REBIND_EVERY == 0

/**
 * One log line per scheduled recovery attempt (issue #755 ladder, #866
 * registration retry). Attempts inside the fast ladder keep the historical
 * `(attempt k/6)` text the device evidence greps; later attempts say
 * `capped` and stay at the ladder's last interval (plus jitter) forever.
 */
internal fun linphoneRecoveryLogLine(code: Int, attempt: Int, jitterMs: Long = 0L): String {
    val delayS = TransportLivenessPolicy.reregisterDelayMs(attempt, jitterMs) / 1000
    return if (attempt <= TransportLivenessPolicy.REREGISTER_FAST_ATTEMPTS) {
        "auto-recovering from SIP $code in ${delayS}s (attempt $attempt/${TransportLivenessPolicy.REREGISTER_FAST_ATTEMPTS})"
    } else {
        "auto-recovering from SIP $code in ${delayS}s (attempt $attempt, capped)"
    }
}

/** Fail-closed token gate decision (#509 HOLD). Pure, table-testable. */
internal enum class RelayTokenGate { NotRelay, TokenPresent, MissingToken }

internal fun relayTokenGate(
    relayPort: Int?,
    token: String?,
    providerWired: Boolean,
): RelayTokenGate = when {
    relayPort == null || relayPort <= 0 -> RelayTokenGate.NotRelay
    !providerWired -> RelayTokenGate.NotRelay
    token.isNullOrBlank() -> RelayTokenGate.MissingToken
    else -> RelayTokenGate.TokenPresent
}

/**
 * Issue #491: Contact URI params for an account registration. Relay
 * accounts append the bridge auth token as `xev=<token>` (the bridge
 * checks the first frame on the loopback connection and strips the
 * param before egress). Pure so the join is table-testable.
 */
internal fun relayContactUriParams(pushParams: String, relayToken: String?): String {
    val token = relayToken?.trim().orEmpty()
    if (token.isEmpty()) return pushParams
    return if (pushParams.isEmpty()) "xev=$token" else "$pushParams;xev=$token"
}

// Compare fields separately because a delimiter can occur in account values.
// Host/port elements come from the resolved descriptor (issue #51) so
// equivalent spellings (scheme prefix, embedded vs field port) compare
// equal and only real route changes force re-registration. The raw
// fallback keeps unparseable stored values (never reachable here in
// production: syncAccounts gates on the descriptor first) comparable.
internal fun SipAccount.linphoneRegistrationFields(
    embeddedRelayPort: Int?,
    contactUriParams: String
): List<Any> {
    val spec = SignalingRoute.resolve(this) as? SignalingRoute.Spec
    return listOf(
    cleanUser, authUsername.trim(), secretFingerprint(password),
    spec?.identityHost ?: domain.trim(),
    spec?.routePort ?: port,
    spec?.routeHostBare ?: outboundProxy.trim(),
    signalingProxyType, signalingProxyHost.trim(),
    signalingProxyPort ?: 0, signalingProxyUsername.trim(), secretFingerprint(signalingProxyPassword),
    signalingProxyAuthRequired, signalingProxyTls, transport, displayName, registerExpirySec,
    useEmbeddedTailscale, mediaEncryption, mediaEncryptionMandatory, mediaRelayPolicy,
    turnRelayHost.trim(), turnRelayPort ?: 0, turnRelayUsername.trim(), secretFingerprint(turnRelayPassword),
    turnRelayRealm.trim(), turnRelayTransport,
    embeddedRelayPort ?: 0, fingerprintContactToken(contactUriParams),
    // Caller ID name feeds the From display name (issue #516); a name-only edit
    // must rebuild the account identity. Compare the sanitized value so whitespace/
    // non-ASCII-only edits that normalize to the same result don't churn registration.
    sanitizeCallerIdName(callerIdName)
    )
}

/**
 * Issue #52 diagnostics scrubbing: the unchanged-account comparison list must
 * never carry raw secrets (a future dump/toString of the map or verdict would
 * leak them). Secrets enter as a stable fingerprint instead: rotation changes
 * the fingerprint (re-register), the unchanged secret keeps it (no churn),
 * and equal secrets compare equal - change-detection semantics are identical
 * to carrying the raw value. Non-secret fields stay verbatim.
 */
// The xev relay token in contact params is a credential (bridge.go:
// "callers must not log it"); the registration-fields compare list must
// carry only its fingerprint, like the password fields (ccpump #875 d2).
internal fun fingerprintContactToken(contactUriParams: String): String {
    val idx = contactUriParams.indexOf("xev=")
    if (idx < 0) return contactUriParams
    val valueStart = idx + 4
    val semi = contactUriParams.indexOf(';', valueStart)
    val valueEnd = if (semi < 0) contactUriParams.length else semi
    val token = contactUriParams.substring(valueStart, valueEnd)
    if (token.isEmpty()) return contactUriParams
    return contactUriParams.substring(0, valueStart) + secretFingerprint(token) +
        contactUriParams.substring(valueEnd)
}

internal fun secretFingerprint(secret: String): String {
    if (secret.isEmpty()) return ""
    val digest = java.security.MessageDigest.getInstance("SHA-256")
        .digest(secret.toByteArray())
    return buildString(16) {
        for (i in 0 until 8) {
            val b = digest[i].toInt() and 0xFF
            append(HEX_DIGITS[b ushr 4])
            append(HEX_DIGITS[b and 0x0F])
        }
    }
}

private const val HEX_DIGITS = "0123456789abcdef"

// #1314: SIP Timer F (32 s) bounds how long an unanswered in-dialog transaction
// may hold the no-reconnect guard; past it the line may recover anyway.
private const val CALL_UPDATE_OPEN_CAP_MS = 32_000L

// #1314: call states that mean an in-dialog INVITE/UPDATE transaction is open
// on this dialog (our re-INVITE in flight, a local hold/resume transition, or
// a remote update awaiting our final response).
private val DIALOG_TRANSACTION_OPEN_STATES = setOf(
    Call.State.Updating,
    Call.State.EarlyUpdating,
    Call.State.Pausing,
    Call.State.Resuming,
    Call.State.UpdatedByRemote,
    Call.State.EarlyUpdatedByRemote,
)

// #1314 settle (D): registration states that are never really broken while an
// in-dialog call update is unanswered - destructive recovery skips them (RANK1:
// recovery skipped unless Failed). Progress and Refreshing have transactions in
// flight, None is the remove/re-add blip window, Cleared is the unregister that
// succeeded - a clean terminal unregister, not a failure, so it must never
// trigger mid-call teardown+rebuild nor open the gate; outside the guard window
// main parity stands (Cleared != Ok stays recovery-eligible, onAppForeground
// Failed||Cleared untouched). Failed stays really broken and recovers.

// #1314 fix (2): the repair pass waits at least this long after the last
// default-network change before sending the ONE repair update, so the SDK
// network monitor's false/true pair and the re-registration settle first.
private const val REPAIR_SETTLE_MS = 1000L
// #1314 fix (2)+(3): safety re-check cadence while a pass waits for registration
// Ok or an open transaction to end (event hooks re-check sooner).
private const val REPAIR_RETRY_MS = 2000L
// #1314 fix (3): an emergency pass retries at this cadence so it is never delayed.
private const val EMERGENCY_RETRY_MS = 250L
// #1314 fix (4): every active call is repaired, held ones (Paused/PausedByRemote)
// and several simultaneous calls included; ringing/setup calls are not active yet.
private val REPAIRABLE_CALL_STATES = setOf(
    Call.State.StreamsRunning,
    Call.State.Paused,
    Call.State.PausedByRemote,
)
// #1314 fix (3): INVITE transactions still open while a call is being set up or
// answered - the repair pass never lands under one of these either.
private val SETUP_TRANSACTION_OPEN_STATES = setOf(
    Call.State.OutgoingInit,
    Call.State.OutgoingProgress,
    Call.State.OutgoingRinging,
    Call.State.OutgoingEarlyMedia,
    Call.State.IncomingReceived,
    Call.State.IncomingEarlyMedia,
    Call.State.PushIncomingReceived,
)

// #1314: registration states that mean "still trying / momentarily absent /
// freshly cleared", never "broken" while an in-dialog call update is unanswered:
// Progress and Refreshing have transactions in flight, None is the
// remove/re-add blip window, Cleared is the unregister that succeeded. Excluded
// from recovery only while a call update is unanswered (RANK1: destructive
// recovery skipped unless Failed); Failed stays really broken and recovers.
private val REG_TRANSITIONING_STATES = setOf(
    RegState.Progress,
    RegState.Refreshing,
    RegState.None,
    RegState.Cleared,
)

/** #1314: SDK-free registration-state view of the liblinphone enum, so the guard seams stay table-testable without the SDK (module tests must stay SDK-free). */
internal enum class RegState { None, Progress, Ok, Cleared, Failed, Refreshing, Unknown }

/** #1314: SDK registration state -> [RegState]; unknown SDK states map to [RegState.Unknown] and keep the seams' fail-closed defaults (recovery owed, not really broken). */
internal fun LinRegState.toRegState(): RegState = when (this) {
    LinRegState.None -> RegState.None
    LinRegState.Progress -> RegState.Progress
    LinRegState.Ok -> RegState.Ok
    LinRegState.Cleared -> RegState.Cleared
    LinRegState.Failed -> RegState.Failed
    LinRegState.Refreshing -> RegState.Refreshing
    else -> RegState.Unknown
}

/**
 * #1314 settle (D): whether one line belongs in the network-return recovery set while an
 * in-dialog call update is unanswered. Ok never needs recovery; still-trying
 * states (Progress/Refreshing, plus the momentary None blip) and Cleared - the
 * unregister that succeeded, a clean terminal unregister rather than a failure
 * - are excluded only while the update is open so their in-flight REGISTER is
 * not reset under the re-INVITE (RANK1: destructive recovery skipped unless
 * Failed); Failed stays really broken and recovers mid-call. Outside the window
 * main parity stands (Cleared != Ok stays eligible; onAppForeground Failed||Cleared untouched).
 *
 * [state] is the SDK-free [RegState] view so module tests stay SDK-free.
 */
internal fun recoveryEligibleWhileUpdateOpen(state: RegState?, updateOpen: Boolean): Boolean {
    if (state == null) return true
    if (state == RegState.Ok) return false
    if (updateOpen && state in REG_TRANSITIONING_STATES) return false
    return true
}

/**
 * #1314: the syncAccounts rebuild decision while a call runs on the line, pure
 * so the planner-mandatory shape is table-testable without the native core:
 * true exactly when the line exists in the engine, a live call is bound to it,
 * and the line is not really broken - i.e. removeAccount must NOT run (the
 * rebuild is deferred until the call ended); Failed stays recoverable and
 * rebuilds at once even mid-call (settle D: Cleared is a clean unregister -
 * postponed like a healthy line, recovery owed outside the guard window).
 */
internal fun churnDeferredWhileCallRunning(
    accountPresent: Boolean,
    liveCall: Boolean,
    reallyBroken: Boolean
): Boolean = accountPresent && liveCall && !reallyBroken

/**
 * #1314 settle (D): really broken = the registration concluded with a failure
 * (Failed only). Cleared ("Unregistration succeeded") is a clean terminal
 * unregister - not a failure - so it never triggers the mid-call destructive
 * teardown+rebuild exception (removeAccount itself produces Cleared) and never
 * opens the refresh gate; its recovery stays owed outside the guard window
 * (onAppForeground Failed||Cleared main parity untouched).
 */
internal fun registrationReallyBrokenState(state: RegState?): Boolean = state == RegState.Failed


/** Production eligibility predicate for the Linphone repair sender. */
internal fun linphoneRepairCallEligible(
    key: String,
    endedKeys: Set<String>,
    repairSentKeys: Set<String>,
    owesHangup: (String) -> Boolean,
): Boolean = key !in endedKeys && key !in repairSentKeys && !owesHangup(key)
