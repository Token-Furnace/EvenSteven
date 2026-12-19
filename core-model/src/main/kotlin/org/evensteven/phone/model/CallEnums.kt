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
    UNKNOWN
}

enum class CallerNameSource {
    CONTACT,
    NETWORK,
    SIP_FROM,
    SYSTEM_CACHED,
    NUMBER,
    CONFERENCE,
    UNKNOWN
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
 */
enum class VideoFailure {
    CAMERA_NOT_WORKING,
    VIDEO_DISPLAY_ERROR,
    UPGRADE_REJECTED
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
    UNKNOWN
}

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

enum class AudioRoute {
    EARPIECE,
    SPEAKER,
    BLUETOOTH,
    WIRED_HEADSET
}
