package org.evensteven.phone.sip

/**
 * #1221 reopen: outcome of re-initializing the microphone capture on a RUNNING
 * call after RECORD_AUDIO was granted mid-call. [Invoked] means the engine
 * accepted and performed the reopen request (stream re-open itself is then
 * engine/SDK behaviour; a device rerun measures whether capture actually
 * flows). [Refused] means no reopen was attempted/performed; the caller must
 * not clear the mic notice and keeps the honest persisted state instead.
 */
sealed class MicReopenResult {
    object Invoked : MicReopenResult()
    data class Refused(val reason: MicReopenRefusal) : MicReopenResult()
}

enum class MicReopenRefusal {
    UNSUPPORTED,
    NO_ENGINE,
    UNKNOWN_CALL,
    CALL_ENDED,
    ENGINE_CLOSED,
    SDK_ERROR,
}
