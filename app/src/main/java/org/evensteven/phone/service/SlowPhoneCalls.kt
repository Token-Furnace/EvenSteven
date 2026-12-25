package org.evensteven.phone.service

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionPlan
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.model.ClosedTranscript
import org.evensteven.phone.model.SlowPhoneCaptions
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.sip.TranscriptionBackendId

/**
 * How each live call is captioned on a slow phone (#834). It only decides: the
 * coordinator applies [wanted] to the call's pipeline. Main thread.
 */
class SlowPhoneCalls(
    private val choice: () -> SlowPhoneCaptions,
) {
    private class Call(var speed: CaptionSpeed)

    private val calls = ConcurrentHashMap<String, Call>()

    private val _plans = MutableStateFlow<Map<String, CaptionPlan>>(emptyMap())

    val plans: StateFlow<Map<String, CaptionPlan>> = _plans.asStateFlow()

    val callKeys: Set<String> get() = calls.keys.toSet()

    fun begin(callKey: String, speed: CaptionSpeed) {
        calls[callKey] = Call(speed)
        publish(callKey)
    }

    /** What the pipeline of this call must do now; null when the call has no captions. */
    fun wanted(callKey: String): CaptionPlan? = calls[callKey]?.let(::plan)

    /** SLOW for this call only. False when the call was already captioned as on a slow phone. */
    fun onFellBehind(callKey: String): Boolean = onSlow(callKey)

    /** Also for a stored speed that was still loading at [begin]. */
    fun onSlow(callKey: String): Boolean {
        val call = calls[callKey] ?: return false
        val first = call.speed != CaptionSpeed.SLOW
        call.speed = CaptionSpeed.SLOW
        publish(callKey)
        return first
    }

    /** Both sides are live and never fell behind in this call. False after [end]. */
    fun bothLive(callKey: String): Boolean = calls[callKey].let { it != null && it.speed != CaptionSpeed.SLOW }

    /** A new answer also counts for the calls of this moment. */
    fun onChoiceChanged() {
        callKeys.forEach(::publish)
    }

    /** Captions ended. */
    fun end(callKey: String) {
        calls.remove(callKey)
        publish(callKey)
    }

    private fun plan(call: Call): CaptionPlan = CaptionPlan.of(call.speed, choice())

    private fun publish(callKey: String) {
        val call = calls[callKey]
        if (call == null) {
            _plans.update { it - callKey }
            return
        }
        _plans.update { it + (callKey to plan(call)) }
    }

    companion object {
        /** Captions on each side: a short or one-sided call proves nothing. */
        const val KEPT_UP_MIN_CAPTIONS = 10

        /** Whether the finished call, live on both sides to its end, shows that the phone keeps up. */
        fun showsKeptUp(transcript: ClosedTranscript?): Boolean =
            transcript?.meta?.actual == TranscriptionBackendId.MOONSHINE.name &&
                CaptionDirection.entries.all { side ->
                    transcript.segments.count { it.direction == side && it.kind == CaptionKind.FINAL } >= KEPT_UP_MIN_CAPTIONS
                }

        /**
         * Whether captions may start for [callKey] while [active] is the call on
         * the screen. In a conference the legs carry other people's voices, which
         * would be captioned as the user's own.
         */
        fun mayStart(callKey: String, active: UnifiedCallInfo?): Boolean = active == null || !active.isConference ||
            (active.callId != callKey && active.conferenceLegs.none { it.callId == callKey })

        /**
         * Whether captions pause after a hold signal.
         * Either side can hold: a resume from one does not end the other's hold.
         */
        fun paused(signalHold: Boolean, call: UnifiedCallInfo?): Boolean =
            signalHold || call?.isOnHold == true
    }
}
