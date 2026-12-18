package org.evensteven.phone.model

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import org.evensteven.phone.R

/** App-side labels for the core-model [CallPhase]/[AudioRoute] enums (#11 slice 2). */
@get:StringRes
val CallPhase.labelRes: Int
    get() = when (this) {
        CallPhase.IDLE -> R.string.phase_ended
        CallPhase.DIALING -> R.string.phase_dialing
        CallPhase.RINGING -> R.string.phase_ringing
        CallPhase.INCOMING -> R.string.phase_incoming
        CallPhase.CONNECTING -> R.string.phase_connecting
        CallPhase.ACTIVE -> R.string.phase_active
        CallPhase.ON_HOLD -> R.string.phase_on_hold
        CallPhase.DISCONNECTING -> R.string.phase_disconnecting
        CallPhase.ENDED -> R.string.phase_ended
    }

@get:StringRes
val AudioRoute.labelRes: Int
    get() = when (this) {
        AudioRoute.EARPIECE -> R.string.audio_earpiece
        AudioRoute.SPEAKER -> R.string.audio_speaker
        AudioRoute.BLUETOOTH -> R.string.audio_bluetooth
        AudioRoute.WIRED_HEADSET -> R.string.audio_headset
    }

@Immutable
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
    val detailBadge: String = "",
    val mediaEncryption: SipMediaEncryption = SipMediaEncryption.NONE,
    val encryptionVerified: Boolean = false,
    val zrtpSasToken: String = "",
    val isVideoCall: Boolean = false,
    val localVideoEnabled: Boolean = false,
    val remoteVideoEnabled: Boolean = false,
    val incomingVideoOffer: Boolean = false,
    val canSwitchCamera: Boolean = false,
    /**
     * Route the app last asked the engine to apply, or null before any
     * request. Reuses [AudioRoute]; there is no parallel route enum.
     */
    val requestedAudioRoute: AudioRoute? = null,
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
    val callerNameAllowsName: Boolean = true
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
}

/**
 * Secondary leg summary. It intentionally carries no hold fields: hold/resume
 * controls are offered only for the primary [UnifiedCallInfo].
 */
@Immutable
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
    val callerNameAllowsName: Boolean = true
)

@Immutable
data class UnifiedCallState(
    val primaryCall: UnifiedCallInfo? = null,
    val secondaryCall: SecondaryCallInfo? = null
) {
    val hasActiveCall: Boolean get() = primaryCall != null
}

/**
 * Cellular caller-name precedence: conference > contact > CNAP > number > fallback.
 * CNAP is trimmed (the former primary-call policy); a non-blank contact or number
 * is returned untrimmed, and a blank contact falls through, matching both former
 * inline merges. A non-null [conference] label wins; the fallback tier is UNKNOWN.
 */
fun resolveCallerName(
    conference: String?,
    contact: String?,
    network: String?,
    number: String,
    fallback: String
): Pair<String, CallerNameSource> {
    if (conference != null) return conference to CallerNameSource.CONFERENCE
    val resolvedContact = contact?.takeIf { it.isNotBlank() }
    if (resolvedContact != null) return resolvedContact to CallerNameSource.CONTACT
    val trimmedNetwork = network?.trim().orEmpty()
    if (trimmedNetwork.isNotBlank()) return trimmedNetwork to CallerNameSource.NETWORK
    if (number.isNotBlank()) return number to CallerNameSource.NUMBER
    return fallback to CallerNameSource.UNKNOWN
}

