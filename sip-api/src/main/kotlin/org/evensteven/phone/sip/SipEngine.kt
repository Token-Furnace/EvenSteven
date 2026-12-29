package org.evensteven.phone.sip

import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.VideoFailure
import org.evensteven.phone.model.VoipMessageStatus

// Issue #532/#49, #750 Part B: the single AudioOnlyProviderPolicy classifier
// moved to :core-model (org.evensteven.phone.model.AudioOnlyProviderPolicy) so
// :data's account-record codec and :sip-api share it without a module cycle.
// sip-api re-exports it via the compatibility typealias in
// AudioOnlyProviderPolicy.kt; callers in this package keep the same name.

/**
 * Issue #49: account identity/policy snapshot captured by the engine at
 * INVITE time, from the same account-meta read used for the enforcement
 * pins. The coordinator builds the call's displayed/pinned identity from
 * this instead of re-reading the (possibly edited/disabled) repository,
 * so the shown line and policy cannot diverge from the enforced pin.
 * [enabledAtPin] is false only for a snapshot built from a disabled
 * account; engines only register enabled accounts, so live snapshots
 * carry true.
 */
data class IncomingAccountSnapshot(
    val lineLabel: String,
    val transportLabel: String,
    val mediaEncryption: SipMediaEncryption,
    val enabledAtPin: Boolean,
    /**
     * Issue #49: the audio-only-provider verdict evaluated from the same
     * INVITE-time account-meta read as the other pins
     * ([AudioOnlyProviderPolicy]). Null means the engine supplied no
     * verdict; the coordinator treats that as fail-closed (audio-only,
     * video denied) instead of re-reading the possibly edited account.
     */
    val audioOnlyProvider: Boolean? = null,
    /**
     * Issue #750 Part B: per-account video permission at INVITE time.
     * Fail-closed false when the engine supplies none.
     */
    val videoEnabled: Boolean = false,
)

/**
 * Callbacks from one [SipEngine] instance to its owner.
 *
 * Ordering and ownership contract (issue #16):
 * - Threading: callbacks are delivered on the main thread. An
 *   adapter must marshal native events through its event poster
 *   before invoking these; the owner is not safe against concurrent
 *   callbacks from one instance.
 * - Scope: every `callKey` is scoped to this engine instance. The
 *   same string reported by a replacement engine is a different
 *   call and must never be merged with the old instance's state.
 * - Registration: [onRegistrationChanged] reports follow
 *   `syncAccounts`/`refreshRegistrations` for accounts the engine
 *   accepted. A refused or removed account reports a
 *   non-registered status instead of silently vanishing; which
 *   non-registered status applies is adapter policy, not part of
 *   this contract.
 * - Incoming: the adapter inserts its live-call entry (and any
 *   encryption/relay pins) BEFORE [onIncomingCall], so the owner
 *   can prove liveness via [SipEngine.isLiveIncomingCall] during
 *   the callback. A call refused before binding reports
 *   [onIncomingRejected] instead and never reaches [onIncomingCall].
 * - Per call: ringing, connected, hold, encryption and video
 *   events for one key arrive in call-state order and stop at the
 *   terminal event. Each adapter emits [onCallEnded] at most once
 *   per `callKey` per instance (ended keys are tombstoned in the
 *   adapter, and the owner tombstones delayed duplicates), and no
 *   callback for a key follows its end from the same instance.
 *   Production disposal refuses to shut an engine down while the
 *   coordinator holds a live or pending call, so shutdown-time
 *   event suppression is unreachable for a published call through
 *   that path; an adapter-internal call unknown to the coordinator
 *   remains a residual asymmetry (recorded at the disposal site).
 * - Ownership and removal: the listener is fixed at construction
 *   (factory-injected, normally an [EngineBinding] wrapping the
 *   real owner); there is no unregister call. The owner
 *   invalidates the binding only AFTER [SipEngine.shutdown] has
 *   returned true, so legitimate final ends emitted during
 *   shutdown still flow; callbacks arriving afterwards from a
 *   replaced instance are dropped silently by the binding, never
 *   forwarded into replacement state. Engines therefore keep
 *   forwarding until closed and emit no call callbacks afterwards.
 */
interface VoipEngineListener {
    fun onRegistrationChanged(status: AccountStatus)
    fun onIncomingCall(
        callKey: String,
        accountId: String,
        number: String,
        name: String,
        hasVideoOffer: Boolean = false,
        hasDisplayName: Boolean = false,
        accountSnapshot: IncomingAccountSnapshot? = null
    )

    /**
     * Issue #49: an incoming call was refused because its local identity
     * could not be resolved unambiguously (or the account is gone). The
     * engine has already declined/will decline the call; this callback
     * makes the refusal visible (log + history) instead of silent. No
     * account was chosen and no default was substituted.
     *
     * Issue #50: also used, with [tier] =
     * [EncryptionGuard.REJECTED_UNPROTECTED_OFFER], when the line requires
     * encryption and the caller offered unencrypted media.
     */
    fun onIncomingRejected(
        callKey: String,
        number: String,
        name: String,
        tier: String,
        candidates: Int
    ) = Unit

    /**
     * Issue #1371: the engine declined/refused an incoming INVITE without it
     * becoming [onIncomingCall]. This happens when a second call from an
     * endpoint already having a live call was folded into that call by the
     * engine's ownership resolution (blank Call-ID with a reused native
     * pointer, or a different dialog), so the coordinator never saw
     * `IncomingReceived` and would otherwise leave no trace.
     *
     * The engine has already declined/will decline the INVITE; the owner should
     * leave the same missed row + notice as a busy decline. Engines that cannot
     * detect such a refusal keep the default no-op (no event, no behaviour
     * change). Implementations must not publish [callKey] as a call; it is an
     * opaque diagnostic key.
     */
    fun onIncomingCallSuppressed(
        callKey: String,
        accountId: String,
        number: String,
        name: String,
        hasVideoOffer: Boolean = false,
        hasDisplayName: Boolean = false,
        accountSnapshot: IncomingAccountSnapshot? = null,
        reason: String = ""
    ) = Unit
    fun onCallRinging(callKey: String, earlyMedia: Boolean)
    fun onCallConnected(callKey: String, codecName: String)
    fun onCallEnded(callKey: String, reason: String)
    fun onRemoteHoldChanged(callKey: String, onHold: Boolean)
    /**
     * Engine-reported LOCAL hold/resume for [callKey]. Remote hold stays on
     * [onRemoteHoldChanged]; implementations must never route one into the other.
     */
    fun onSipLocalHoldChanged(callKey: String, onHold: Boolean) = Unit
    /**
     * The engine put [callKey] on hold for a moment by itself (see [SipEngine.reopenMicCapture]) and
     * could not end that hold. The call is really on hold now and has to show it (#1564).
     */
    fun onSipHoldNotEnded(callKey: String) = Unit
    fun onCallEncryptionChanged(
        callKey: String,
        encryption: SipMediaEncryption,
        verified: Boolean,
        sasToken: String
    ) = Unit
    fun onCallVideoStateChanged(
        callKey: String,
        localVideoEnabled: Boolean,
        remoteVideoEnabled: Boolean,
        incomingVideoOffer: Boolean,
        canSwitchCamera: Boolean,
        codecName: String = ""
    ) = Unit
    fun onAudioDevicesChanged()
    /**
     * Engine-classified audio route for [callKey] after applying [requested].
     * [playback] and [capture] are route classes only (never device names or
     * addresses); null means that side could not be confirmed. Implementations
     * must ignore reports for a call they no longer own.
     */
    fun onAudioRouteReported(
        callKey: String,
        requested: AudioRoute,
        playback: AudioRoute?,
        capture: AudioRoute?
    ) = Unit
    fun onSipLog(line: String)
    /**
     * #1314 settle: every in-dialog INVITE/UPDATE transaction on this engine's
     * calls has settled (or auto-released past SIP Timer F) - no unanswered call
     * update remains anywhere on this engine. A registration refresh that was
     * deferred while one was open is owed now. Default no-op: engines without
     * transaction tracking never defer a refresh, so nothing is owed.
     */
    fun onCallTransactionsIdle() = Unit
    /**
     * A mid-call audio->video upgrade re-INVITE was rejected (issue #532):
     * the existing audio call stays up; [reason] carries the SIP code +
     * phrase when the engine parsed one (e.g. "SIP 488 Not Acceptable
     * Here"), else a plain engine description. Engine-neutral: engines
     * report it, the coordinator owns the user message.
     */
    fun onSipVideoUpgradeRejected(callKey: String, reason: String) = Unit

    /**
     * Media item (b): the engine could not start or use the camera for
     * [callKey]; the local picture is not being sent. Engines without a
     * camera-failure surface keep the no-op default (no event, no banner).
     */
    fun onSipCameraNotWorking(callKey: String) = Unit

    /**
     * Media item (b): the engine failed to display the remote video for
     * [callKey]. Same default no-op rule as [onSipCameraNotWorking].
     */
    fun onSipVideoDisplayError(callKey: String) = Unit

    /**
     * #834: [callKey] runs on audio only although video was wanted, or its
     * video was just switched off; [failure] says why.
     */
    fun onSipVideoUnavailable(callKey: String, failure: VideoFailure) = Unit

    /**
     * #1371: the engine/SIP stack refused an incoming INVITE before the app
     * ever saw it as a live call (no [onIncomingCall]). Typical case:
     * liblinphone declines a second incoming call as busy/duplicated before
     * creating a Call object, so the coordinator's normal busy-decline path
     * never runs and the refused call would leave no trace.
     *
     * [callId] is the SIP Call-ID when known (stable across retransmissions;
     * empty when unavailable). [accountId]/[accountSnapshot] identify the
     * local account resolved the same way as an ordinary incoming INVITE
     * (empty accountId + null snapshot when unbindable). The coordinator owns
     * screening, missed-call recording, notification and dedupe.
     *
     * Default no-op keeps engine adapters that have no such early-refusal
     * surface (e.g. baresip) source-compatible.
     */
    fun onIncomingCallRefusedBeforeNotify(
        callId: String,
        accountId: String,
        number: String,
        name: String,
        hasDisplayName: Boolean,
        accountSnapshot: IncomingAccountSnapshot? = null
    ) = Unit
    fun onSipMessageReceived(
        accountId: String,
        fromAddress: String,
        fromName: String,
        body: String,
        messageId: String
    ) = Unit
    fun onSipMessageStateChanged(
        messageId: String,
        status: VoipMessageStatus,
        errorDetail: String
    ) = Unit
}

/**
 * Main-thread SIP contract. Call keys remain scoped to one engine
 * instance; see [VoipEngineListener] for the callback ordering and
 * ownership contract every adapter must follow.
 *
 * Lifecycle (see [EngineLifecycle]): the instance is CREATED at
 * construction, moves to RUNNING on the first [syncAccounts], and
 * [shutdown] closes it terminally and idempotently — a closed
 * instance is never restarted; starting fresh means constructing a
 * new instance through the factory. The listener is supplied once
 * at construction by the caller that owns the instance. Engines
 * never construct, switch to, or register accounts on another
 * engine or line, and commands addressed to unknown or ended keys
 * fail closed instead of reviving the call.
 */
interface SipEngine {
    fun getAudioCodecs(): List<AudioCodecInfo>
    fun applyAudioCodecPreferences(preferences: List<AudioCodecPreference>)
    fun sendSipMessage(accountId: String, target: String, body: String): String?
    fun syncAccounts(list: List<SipAccount>)
    fun refreshRegistrations()
    /**
     * #1241: DNS servers changed on the active network (Linphone's own watcher
     * is off). Default no-op keeps other engines unchanged; empty list keeps
     * the previous set (guard upstream).
     */
    fun onDnsServers(dns: List<String>) {}
    fun onAppForeground()
    fun onNetworkAvailable()
    fun onPushWake()
    fun removeAll()
    /**
     * Issue #46: terminally close this engine instance, as distinct
     * from [removeAll] (the account reset, which stays RUNNING; see
     * [EngineLifecycle]). One-shot contract: a closed instance is
     * never restarted — CLOSED is terminal in [EngineLifecycle], and
     * starting fresh means constructing a new instance.
     *
     * Returns true only when this instance is now terminally closed;
     * a repeat call on an engine that implements this also returns
     * true (idempotent). Returns false when shutdown is not
     * implemented or could not complete: the coordinator must then
     * abort disposal and keep the old engine rather than replacing
     * a still-live native engine. Default off (issue #46 staging):
     * engines without a verified implementation return false.
     */
    fun shutdown(): Boolean = false
    fun makeCall(
        accountId: String,
        target: String,
        withVideo: Boolean = false,
        onCreated: (String) -> Unit = {}
    ): String?
    /**
     * An emergency call goes through even where the line asks for encrypted or
     * relayed media; the caller is then warned that the call is not encrypted.
     * RFC 6881 section 3: an emergency call is not blocked by optional settings.
     * Default implementation ignores [allowUnencrypted] and [allowPathSkip] flags
     * (Baresip per-account requirements; known gap for default impl).
     */
    fun makeEmergencyCall(
        accountId: String,
        target: String,
        withVideo: Boolean = false,
        allowUnencrypted: Boolean = true,
        allowPathSkip: Boolean = true,
        onCreated: (String) -> Unit = {}
    ): String? = makeCall(accountId, target, withVideo, onCreated)
    fun answer(key: String, withVideo: Boolean = false)
    fun setVideoWindows(remoteView: Any?, previewView: Any?)
    fun setVideoEnabled(key: String, enabled: Boolean)
    fun respondToRemoteVideoUpgrade(key: String, accept: Boolean)
    fun switchCamera(): Boolean
    fun canSwitchCamera(): Boolean
    fun verifyZrtpSas(key: String, verified: Boolean)
    /** True means the request was accepted. Call termination can be asynchronous. */
    fun decline(key: String, busy: Boolean = false): Boolean
    fun hangup(key: String): Boolean
    fun hasCall(key: String): Boolean

    /**
     * #1330 marker (sip-net settle ask on #1330, agreed by silence): true while
     * [key]'s call owes its hang-up - its end was deferred because the
     * transport could not be proven alive (offline End, media-loss defer), and
     * the BYE is owed until the line registers again (#1330 spec item 5). Such
     * a call must hang up first: it is never repaired or resumed meanwhile.
     * Default off: engines without deferred-end debt report false, so baresip
     * and the fakes are unchanged.
     */
    fun owesHangup(key: String): Boolean = false

    /**
     * #1330 push seam (sip-net settle ask on #1330, agreed by silence): record
     * ([owed]=true) or discharge ([owed]=false) the deferred-end debt for
     * [key]'s call. The coordinator calls true when it records the debt for the
     * deferred end (PendingByeTracker.record site) and false when discharged
     * (confirmDone / dialog gone). Default no-op.
     */
    fun noteOwedHangup(key: String, owed: Boolean) {}

    /**
     * Issue #55: true only when [key] is a live, not-yet-answered incoming
     * call in this engine right now (not ended, not answered elsewhere, not
     * merely a stale entry awaiting `Released`). The coordinator consults
     * this before attaching a Telecom connection, starting ringing, or
     * publishing an answer, because the call snapshot alone cannot see a
     * remote cancel/answer-elsewhere whose callback has not been processed
     * yet. Default fail-closed: engines that cannot prove liveness refuse.
     */
    fun isLiveIncomingCall(key: String): Boolean = false
    /** Deliver a missed end if known. Return true only for a positively identified live call. */
    fun reconcileEnd(key: String): Boolean = false
    fun getCallStats(key: String): SipCallStatsSnapshot?
    fun setMute(muted: Boolean)
    /**
     * #1221/#1564: reopen capture on a call answered while RECORD_AUDIO was unavailable.
     * [MicReopenResult.Invoked] means the engine accepted the request; packet counts
     * establish whether sound later flows. [MicReopenResult.Refused] means no reopen
     * was accepted, so the host keeps the honest persisted notice state. Engines without
     * a supported capture-reopen seam keep the default refusal.
     */
    fun reopenMicCapture(key: String): MicReopenResult = MicReopenResult.Refused(MicReopenRefusal.UNSUPPORTED)
    /** Returns true only when the native hold command was accepted for the live call. */
    fun setHold(key: String, hold: Boolean): Boolean

    /**
     * #834: enable or disable the engine's PCM tap at the engine level (for
     * Linphone: install the tap filter in the echo-canceller slot). Engines
     * without a tap keep the default no-op and the stock audio path; the
     * change applies to calls whose audio stream is created afterwards.
     */
    fun setPcmTapEnabled(enabled: Boolean) {}

    /**
     * #834 captions: attach (or detach, with null) the PCM tap consumer for
     * [callKey]. An engine that can feed decoded call audio implements this
     * and tags every frame with its direction and observed rate; the default
     * is a no-op so every other engine and the engineFree variant compile
     * unchanged. The engine feeds the sink off the audio thread, with a
     * single producer per direction ([org.evensteven.phone.sip.PcmTapQueue]
     * is the reference sink), only while a call for [callKey] is live.
     */
    fun setPcmTapSink(callKey: String, sink: PcmTapSink?) {}

    /**
     * Issue #57: whether this engine build can hold/resume at all, so the
     * coordinator can hide the tile instead of offering an action that can
     * only fail on tap. Default FALSE (engine-interchangeability principle):
     * an engine must claim hold support explicitly — Linphone via its
     * pause/resume acceptance, baresip via its port capabilities — never
     * inherit a capability it has not proven.
     */
    fun canHold(): Boolean = false

    /**
     * Whether the Bluetooth headset audio link is up right now: profile audio
     * connected (BluetoothHeadset.isAudioConnected) or BLE comm device
     * (AudioManager.communicationDevice TYPE_BLE_HEADSET).
     *
     * Returns null when BLUETOOTH_CONNECT is missing or the engine cannot
     * observe headset state: the coordinator must never guess. Default null
     * (engine cannot report). Linphone overrides.
     */
    fun headsetAudioUp(): Boolean? = null

    /** #1460: ask Android for the headset link again; the plain route apply skips a device already chosen. */
    fun retryHeadsetAudio(key: String) = Unit

    /**
     * #1477: the headset refused the voice link (never connected, or refused
     * again after the retry), so Android keeps the microphone on the dead SCO
     * link and the other side hears nothing. Give the microphone back to the
     * phone: release the Bluetooth communication device, reselect the phone's
     * capture (and a dead Bluetooth playback) in the SDK, and rebuild the sound
     * stream on the phone devices. Engines without Bluetooth keep the default
     * no-op. [allowHold] false on an emergency call: the microphone recovery
     * releases the link without the hold/resume the other side would see.
     */
    fun restorePhoneMicrophone(key: String, allowHold: Boolean = true) = Unit

    /**
     * #1477 WATCHEXCLUDE: whether at least one connected headset profile device
     * can carry a call and is not a wrist watch. Default false.
     */
    fun connectedCallHeadsetNotWatch(): Boolean = false

    /** #834: false = this phone never does video (no hardware codec); grey the video buttons. */
    fun canUseVideo(): Boolean = false

    /**
     * Issue #60 S2 recording staging, default-off and unconsumed by the UI
     * or coordinator in this change: the defaults fail closed. Implementations
     * must return true only for engine-confirmed recording state (never on a
     * merely requested start), and any future persistent indicator must
     * follow that confirmed state. On-device behaviour is unverified.
     */
    fun canRecordCall(): Boolean = false

    /** Staged default-off; see [canRecordCall]. [path] is the store-chosen file. */
    fun startRecording(key: String, path: String): Boolean = false

    /** Staged default-off; see [canRecordCall]. */
    fun stopRecording(key: String): Boolean = false
    /**
     * Issue #59: explicit conference capability. True only when this engine
     * build has a device-verified conference implementation; the
     * coordinator offers merge only then (unsupported combinations stay
     * unavailable instead of failing on tap). Default off.
     */
    fun canConference(): Boolean = false

    /**
     * Issue #59 staging, unconsumed: merge the given live calls into a
     * conference. True only when the engine accepted the request.
     * Default off — an engine without a verified conference
     * implementation returns false. The Linphone implementation is
     * unverified on device.
     */
    fun mergeIntoConference(keys: List<String>): Boolean = false
    /**
     * Issue #59 staging, unconsumed: remove one live call from a
     * conference. True only when the engine accepted the request.
     * Default off; the Linphone implementation is unverified on device.
     */
    fun removeParticipant(key: String): Boolean = false
    /**
     * Sends one SIP DTMF digit. Returns true only when the normalized digit was
     * accepted by the engine/SDK; false when refused (unknown call, call on
     * hold, unsupported, invalid digit, or send failure). Callers must not log
     * the digit.
     */
    fun sendDtmf(key: String, digit: Char): Boolean
    fun setAudioRoute(key: String?, route: AudioRoute)

    /**
     * #831: first half of leaving Bluetooth. Moves only the call's player to
     * [route] while the headset link is still up. Returns true when it did;
     * the caller then waits [BluetoothAudioRoutePolicy.PLAYER_MOVE_WAIT_MS]
     * before it releases the headset and calls [setAudioRoute].
     */
    fun movePlayerOffBluetooth(key: String, route: AudioRoute): Boolean = false
    fun availableRoutes(): Set<AudioRoute>

    /**
     * Routes whose capture (microphone) device is currently available.
     * Default mirrors [availableRoutes] for engines that do not expose a
     * separate record-capable enumeration (playback-only ports); engines
     * with distinct record-capable devices override (#178 F12).
     */
    fun availableCaptureRoutes(): Set<AudioRoute> = availableRoutes()
    fun currentRoute(key: String?): AudioRoute?

    /**
     * Issue #52/#53: whether this engine build can itself restrict media to a
     * TURN relay (standalone `RELAY_ONLY` without the SOCKS5+TURN network
     * plugin below the engine). Default FALSE (engine-interchangeability
     * principle, same contract as [canHold]): an engine must claim native
     * relay support explicitly and honestly, never inherit a capability it
     * has not proven. This answers only for engine-level relay: the plugin
     * relay path is enforced below every engine by [SocksTurnRelayPolicy],
     * is admitted regardless of this answer, and is not disabled by false.
     * Consumers must never gate the plugin path on this query.
     */
    fun canNativeRelay(): Boolean = false

    /**
     * Issue #52/#53: trigger an in-dialog SIP re-INVITE on active calls whose
     * account is bound to the rebound SOCKS5+TURN network-plugin relay
     * identified by [relayKey] (or all active SOCKS5+TURN calls when [relayKey]
     * is blank). Engine-neutral contract shared by Linphone and Baresip.
     * Default no-op for engines/fakes without plugin-relayed calls.
     */
    fun reinviteActiveRelayCalls(relayKey: String = "") = Unit

    /**
     * #1314: whether a registration refresh may run right now. False only
     * while an in-dialog call update is unanswered AND no line is really
     * broken: the refresh must not reconnect a freshly registered line under
     * an open re-INVITE (RFC 3261 section 14.2). Default true: engines without
     * the guard never block a refresh.
     */
    fun refreshGate(): Boolean = true

    /**
     * Issue #52/#53: fail-closed termination of live calls bound to the
     * SOCKS5+TURN network-plugin relay identified by [relayKey] after an
     * unrecoverable TURN refresh/media failure. Never falls back to direct
     * media and never logs [relayKey] or sensitive details from [reason].
     * Default no-op for engines/fakes without plugin-relayed calls.
     */
    fun terminateRelayCallsOnFailure(relayKey: String, reason: String) = Unit

    /**
     * Whether the engine may end a call by itself because no audio arrives.
     * Applies to all its calls. Default no-op for engines without such a timer.
     */
    fun setHangUpOnSilence(enabled: Boolean) = Unit
}
