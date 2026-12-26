package org.evensteven.phone.model

enum class CallTransportType {
    CELLULAR,
    SIP
}

enum class CallDirection {
    INCOMING,
    OUTGOING,
    MISSED,
    REJECTED,
    BLOCKED,
    ANSWERED_ELSEWHERE,
    VOICEMAIL,
    /**
     * A failed / ended-early outgoing call: the call was not answered by the
     * user and did not reach a normal end. Not a user-answered normal end.
     */
    FAILED,
    UNKNOWN
}

/** Stable label key (#20 slice 2): app-side resolver maps [labelKey] to the localized string resource. */
val CallDirection.labelKey: String get() = name

enum class CallerNameSource {
    CONTACT,
    NETWORK,
    SIP_FROM,
    SYSTEM_CACHED,
    NUMBER,
    CONFERENCE,
    UNKNOWN,
    BUILT_IN
}

/** Engine-confirmed recording state for a call (issue #60 staging; default OFF, unconsumed). */
enum class RecordState {
    OFF,
    RECORDING,
    FAILED
}

/**
 * User-visible reason the video part of a call is not working, or null when
 * nothing failed. Video is SIP-only; cellular calls never carry one.
 * [CAMERA_NOT_WORKING]/[VIDEO_DISPLAY_ERROR] come from the engine's media
 * callbacks, [UPGRADE_REJECTED] from a refused mid-call video upgrade.
 * #834: [NO_HARDWARE_CODEC] means this phone cannot run the video in hardware
 * (video never falls back to the CPU), [NO_SHARED_CODEC] that the other side
 * offered none of our codecs. The call goes on with audio in both cases.
 */
enum class VideoFailure {
    CAMERA_NOT_WORKING,
    VIDEO_DISPLAY_ERROR,
    UPGRADE_REJECTED,
    NO_HARDWARE_CODEC,
    NO_SHARED_CODEC
}

/**
 * Local hold source of truth. [PENDING_HOLD]/[PENDING_RESUME] are requests
 * awaiting SIP confirmation; only confirmation writes [HELD]/[IDLE].
 * [UNCERTAIN] means an engine accepted a request but never confirmed it: it is
 * not a request and offers no hold/resume control.
 */
enum class LocalHoldState {
    IDLE,
    HELD,
    PENDING_HOLD,
    PENDING_RESUME,
    UNCERTAIN
}

/**
 * Post-call disposition preserved alongside [CallDirection].
 *
 * This is a provider/history fact only: it is never a screening decision and
 * carries no screening reason. [ANSWERED] means the record was handled (the
 * provider type says so), never that a call was connected for any duration.
 */
enum class CallOutcome {
    BLOCKED,
    REJECTED,
    MISSED,
    ANSWERED,
    /** The call ended as a failure / ended-early rather than a normal answered end. */
    FAILED,
    UNKNOWN
}

/** Stable label key (#20 slice 2): null when the outcome carries no localized word (UNKNOWN); app-side resolver maps [labelKey] to the localized string resource. */
val CallOutcome.labelKey: String?
    get() = if (this == CallOutcome.UNKNOWN) null else name

enum class CallPhase {
    IDLE,
    DIALING,
    RINGING,
    INCOMING,
    CONNECTING,
    ACTIVE,
    ON_HOLD,
    DISCONNECTING,
    ENDED
}

/** Stable label key (#20 slice 2): app-side resolver maps [labelKey] to the localized string resource. */
val CallPhase.labelKey: String get() = name

enum class AudioRoute {
    EARPIECE,
    SPEAKER,
    BLUETOOTH,
    WIRED_HEADSET
}

/** Stable label key (#20 slice 2): app-side resolver maps [labelKey] to the localized string resource. */
val AudioRoute.labelKey: String get() = name
