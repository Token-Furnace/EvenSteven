package org.evensteven.phone.ui.incall

import org.evensteven.phone.model.CallTransportType

/**
 * The camera-permission-gated video action deferred from an in-call tap.
 *
 * The tap handler cannot run before the CAMERA permission result arrives, and a
 * lambda cannot be stored in a Bundle, so the action is kept as this small
 * discriminator next to the call it was requested for.
 */
enum class PendingVideoAction {
    /** Answer the incoming call with video (camera permission first). */
    ANSWER_WITH_VIDEO,

    /** Turn local video on for the current call. */
    TOGGLE_VIDEO,

    /** Accept the remote video upgrade offer for the current call. */
    ACCEPT_REMOTE_UPGRADE
}

/**
 * Saveable form of a deferred video action, bound to the call that requested it.
 *
 * [encode]/[decode] round-trip through `rememberSaveable` as plain strings, so an
 * activity recreation while the permission prompt is up restores the intent
 * instead of silently dropping it. [canRunFor] reuses the same stale-call guard
 * as every other in-call action: a restored request never retargets another call.
 */
data class PendingVideoRequest(
    val callId: String,
    val transport: CallTransportType,
    val action: PendingVideoAction
) {
    /** Saveable primitive encoding: the action lambda never enters the Bundle. */
    fun encode(): List<String> = listOf(callId, transport.name, action.name)

    /** True only while [callId]/[transport] still identify the rendered call. */
    fun canRunFor(currentCallId: String?, currentTransport: CallTransportType?): Boolean =
        InCallLogic.isCurrentCall(callId, transport, currentCallId, currentTransport)

    /**
     * CAMERA was denied: the user still said "answer", so this call is answered
     * with audio. RFC 3264 section 6 allows that: "To reject an offered stream,
     * the port number in the corresponding stream in the answer MUST be set to
     * zero", while the other streams are accepted. A denied in-call toggle or
     * remote upgrade, or a request for another call, only shows the message.
     */
    fun answersWithAudioOnDenial(currentCallId: String?, currentTransport: CallTransportType?): Boolean =
        action == PendingVideoAction.ANSWER_WITH_VIDEO && canRunFor(currentCallId, currentTransport)

    companion object {
        /**
         * Restores an encoded request, or null when nothing valid was saved:
         * absent/truncated state and unknown names (for example an enum renamed
         * by an app update) drop the pending action instead of throwing.
         */
        fun decode(saved: List<String>?): PendingVideoRequest? {
            if (saved == null || saved.size != 3) return null
            val transport = CallTransportType.entries.firstOrNull { it.name == saved[1] } ?: return null
            val action = PendingVideoAction.entries.firstOrNull { it.name == saved[2] } ?: return null
            return PendingVideoRequest(saved[0], transport, action)
        }
    }
}
