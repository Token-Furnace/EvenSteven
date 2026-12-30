package org.evensteven.phone.model

/**
 * The action and reason of call screening for a call that was not refused, by
 * the names :screening-core gives them (`CallAction.key` and `RejectReason`).
 */
data class ScreeningNote(val action: String, val reason: String)

/**
 * ScamCallCheck lookup verdict carried to the UI (ES-PEI23). Fields mirror the
 * provider response the engine parsed: risk.level acts on "suspicious" only,
 * community.reportCount is the actual count, links.canonical is the validated
 * attribution target. Null fields mean absent from the response.
 */
data class ScamCallCheckVerdict(
    val riskLevel: String? = null,
    val reportCount: Int? = null,
    val canonicalUrl: String? = null
)

/**
 * ES-PEI23 stale-display carry: every lifetime fact a queued ScamCallCheck
 * result was resolved under, revalidated against the call instance's current
 * gate before any display. A mismatch discards silently, no display or state
 * change.
 */
data class ScamCallCheckCarry(
    val lifetimeToken: Long = 0L,
    val generation: Long = -1L,
    val resolvedLineKey: String? = null,
    val callerIdentity: String? = null,
    val consentGeneration: Long = -1L,
    val consentLine: String? = null,
    /** ES-PEI23 REVOCATION-FOLD: the lookup's canonical digits this verdict was resolved under. */
    val digits: String? = null,
)

data class UnifiedCallInfo(
    val callId: String,
    val transportType: CallTransportType,
    val lineId: CallLineId?,
    val lineLabel: String,
    val remoteNumber: String,
    val remoteName: String,
    val contactPhotoUri: String? = null,
    val nameSource: CallerNameSource = CallerNameSource.UNKNOWN,
    val isIncoming: Boolean,
    val phase: CallPhase = CallPhase.IDLE,
    val connectedAtMs: Long = 0L,
    /**
     * Monotonic elapsedRealtime stamp at connection, in ms (#606).
     * When present (non-zero) alongside [connectedAtMs], durations are computed
     * from it so wall-clock jumps cannot move the in-call timer or history
     * duration. Defaults to 0 so legacy/stampless calls keep the wall path.
     */
    val connectedElapsedMs: Long = 0L,
    val isMuted: Boolean = false,
    val localHold: LocalHoldState = LocalHoldState.IDLE,
    val remoteHold: Boolean = false,
    /**
     * Native/Telecom capability input. SIP engines still enforce their own
     * hold support inside the adapter; this field does not claim engine capability.
     */
    val engineCanHold: Boolean = true,
    val canMerge: Boolean = false,
    val isConference: Boolean = false,
    val conferenceCount: Int = 0,
    val conferenceLegs: List<ConferenceLeg> = emptyList(),
    val audioRoute: AudioRoute = AudioRoute.EARPIECE,
    val availableRoutes: Set<AudioRoute> = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER),
    /**
     * Capture-side route availability, parallel to [availableRoutes]
     * (playback). Defaults to the playback set for engines/models that do
     * not expose record-capable enumeration separately (#178 F12).
     */
    val availableCaptureRoutes: Set<AudioRoute> = availableRoutes,
    val detailBadge: String = "",
    /** Spam list naming this caller, for the warning while it rings. */
    val spamListName: String? = null,
    val mediaEncryption: SipMediaEncryption = SipMediaEncryption.NONE,
    /** SIP for this call runs over TLS (#50). False also means unknown. */
    val signalingEncrypted: Boolean = false,
    /** Merged calls only: how well the other leg is protected (#50). */
    val mergedLegProtection: CallProtection? = null,
    val encryptionVerified: Boolean = false,
    val zrtpSasToken: String = "",
    val isVideoCall: Boolean = false,
    val localVideoEnabled: Boolean = false,
    /** Whether the own picture PIP is visible in the UI. Hiding it only removes
     *  the preview UI; video continues to be sent. Defaults to true for backward
     *  compatibility.
     */
    val selfViewVisible: Boolean = true,
    val remoteVideoEnabled: Boolean = false,
    val incomingVideoOffer: Boolean = false,
    val canSwitchCamera: Boolean = false,
    /**
     * Route the app last asked the engine to apply, or null before any
     * request. Reuses [AudioRoute]; there is no parallel route enum.
     */
    val requestedAudioRoute: AudioRoute? = null,
    /**
     * #1160: true once the USER picked a route in this call (audio tile /
     * chooser tap via the coordinator's public selectAudioRoute). Video
     * upgrade paths must not override a user pick by forcing SPEAKER;
     * system dispatches (video upgrade itself, preselect, auto BT moves)
     * never set this. Per-call: a fresh call starts false.
     */
    val audioRouteChosenByUser: Boolean = false,
    /**
     * Playback route the engine classified as actually applied. Null means
     * unknown: no engine event has confirmed a route (never inferred from
     * the request).
     */
    val confirmedAudioRoute: AudioRoute? = null,
    /**
     * Capture/microphone route the engine classified as actually applied.
     * Null means unknown. Category only - never a device name or address.
     */
    val confirmedCaptureAudioRoute: AudioRoute? = null,
    val recordState: RecordState = RecordState.OFF,
    val canRecord: Boolean = false,
    /**
     * Additive and defaulted, last for positional compatibility (issue
     * #29/#30): whether the caller-name presentation policy allows the name
     * to show (`presentationAllowsIdentity(...).showName` for cellular).
     * Defaults true so SIP and legacy constructions keep their behaviour;
     * the cellular manager sets it from the presentation decision.
     */
    val callerNameAllowsName: Boolean = true,
    /**
     * Additive and defaulted, last for positional compatibility: the last
     * engine-reported video problem (camera unavailable, remote display
     * error, rejected upgrade), or null. Cleared when video actually works
     * or a new video attempt starts; the in-call banner reads it.
     */
    val videoFailure: VideoFailure? = null,
    /**
     * Additive and defaulted, last for positional compatibility (issue
     * #49): the audio-only-provider verdict pinned from the engine's
     * INVITE-time account snapshot. True denies video, false allows it,
     * and null means legacy/no pin: the answer path then reads the live
     * account domain exactly as before. Never re-derived from the
     * repository once pinned.
     */
    val pinnedAudioOnlyProvider: Boolean? = null,
    /**
     * Additive and defaulted, last for positional compatibility (issue #595
     * R4, reshaped by #833): the two-line failure presentation for
     * [videoFailure] when the engine's rejection reason parsed to a SIP final
     * response - main line = the reason phrase exactly as received, code line
     * = `SIP 488` (+ `Q.850 n` from a Reason header). Null for camera/display
     * failures and for unparseable or engine-local reasons, so server text
     * never reaches the in-call banner. Cleared together with [videoFailure].
     */
    val videoFailureDetail: SipFailureText? = null,
    /** What call screening decided about this incoming call; null when it rings as usual. */
    val screening: ScreeningNote? = null,
    /**
     * Additive and defaulted, last for positional compatibility: far-end media
     * flows before the answer (early media - ringback or an announcement while
     * the call still rings). Once true, the negotiated early-media encryption
     * replaces CHECKING: plain shows the red UNENCRYPTED banner, protected
     * shows nothing; CHECKING stays only for the pre-media window.
     */
    val earlyMediaFlowing: Boolean = false,
    /**
     * Issue #750 Part B: account's video permission pinned from the
     * INVITE-time snapshot (incoming) — gates answer-with-video/upgrade
     * offers in UI. Fail-closed false when no snapshot supplied it.
     */
    val videoEnabled: Boolean = false,
    /** The carrier's caller ID, when another name took [remoteName] (#1489). */
    val sentName: String = "",

    /**
     * ScamCallCheck verdict for this call while it rings (ES-PEI23). Set only
     * while the same callId is INCOMING; display gates on phase, so answer/end
     * clear it from the surface immediately. Null until the lookup delivers.
     */
    val scamVerdict: ScamCallCheckVerdict? = null,
) {
    /**
     * Display only. The two sources stay independent: [localHold] is our
     * request/confirmed state and [remoteHold] is what the peer or PBX reports.
     * A pending resume keeps the last confirmed "held" display until it is
     * confirmed or expires (no early publish); pending hold stays unheld.
     */
    val isOnHold: Boolean
        get() = localHold == LocalHoldState.HELD ||
            localHold == LocalHoldState.PENDING_RESUME ||
            // An uncertain call shown ON_HOLD may be paused: keep the display
            // consistent with the phase. canHold/canResume stay false.
            (localHold == LocalHoldState.UNCERTAIN && phase == CallPhase.ON_HOLD) ||
            remoteHold

    /** A local hold/resume request is awaiting SIP confirmation. */
    val holdPending: Boolean
        get() = localHold == LocalHoldState.PENDING_HOLD || localHold == LocalHoldState.PENDING_RESUME

    /** Resume is offered only for a confirmed local hold. Remote hold is not resumable. */
    val canResume: Boolean
        get() = transportType == CallTransportType.SIP &&
            localHold == LocalHoldState.HELD &&
            (phase == CallPhase.ACTIVE || phase == CallPhase.ON_HOLD)

    /**
     * Cellular keeps its Telecom capability. SIP derives the gate from the call
     * state; the engine adapter still enforces its own native hold support.
     */
    val canHold: Boolean
        get() = when (transportType) {
            CallTransportType.CELLULAR -> engineCanHold
            CallTransportType.SIP -> engineCanHold &&
                phase == CallPhase.ACTIVE &&
                localHold == LocalHoldState.IDLE &&
                !remoteHold
        }

    /**
     * The single in-call hold/resume tile: enabled to put an active call on
     * hold ([canHold]) and again to resume a confirmed held call
     * ([canResume], #57). Pending requests leave both false, so rapid taps
     * cannot fire a second request while confirmation is outstanding.
     */
    val canToggleHold: Boolean
        get() = canHold || canResume

    /**
     * DTMF may be entered and sent only while this call is ACTIVE (issue
     * #29/#30 keypad gating). Both transports enforce ACTIVE-only below
     * this: cellular `sendDtmf` requires `STATE_ACTIVE`, SIP
     * `dtmfTargetCall` requires an active snapshot. Gating the keypad on
     * the same phase keeps every visible key live — digits pressed while
     * RINGING/CONNECTING/ON_HOLD are never silently dropped.
     */
    val canSendDtmf: Boolean
        get() = phase == CallPhase.ACTIVE
}

/**
 * Secondary leg summary. It intentionally carries no hold fields: hold/resume
 * controls are offered only for the primary [UnifiedCallInfo].
 */
data class SecondaryCallInfo(
    val callId: String,
    val transportType: CallTransportType,
    val remoteName: String,
    val nameSource: CallerNameSource = CallerNameSource.UNKNOWN,
    val remoteNumber: String,
    val phase: CallPhase,
    val lineLabel: String,
    /**
     * Additive and defaulted, last for positional compatibility (issue
     * #29/#30): mirrors [UnifiedCallInfo.callerNameAllowsName] for the
     * secondary leg. Defaults true; the cellular manager and
     * `cellularAsSecondary` set it from the presentation decision.
     */
    val callerNameAllowsName: Boolean = true,
    /** The carrier's caller ID, when another name took [remoteName] (#1489). */
    val sentName: String = "",
    /** The waiting card needs only the warning, never the lookup details. */
    val possibleSpam: Boolean = false,
)

data class UnifiedCallState(
    val primaryCall: UnifiedCallInfo? = null,
    val secondaryCall: SecondaryCallInfo? = null
) {
    val hasActiveCall: Boolean get() = primaryCall != null
}

