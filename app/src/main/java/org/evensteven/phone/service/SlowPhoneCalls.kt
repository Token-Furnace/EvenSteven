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
import org.evensteven.phone.model.NearCaptions
import org.evensteven.phone.model.SlowPhoneCaptions
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.sip.TranscriptionBackendId

/**
 * How each live call is captioned on a slow phone, and who owns its saved
 * audio (#834). It only decides: the coordinator applies [wanted] to the
 * call's pipeline. Main thread, except [takeAudio] and [discardUnclaimed].
 */
class SlowPhoneCalls(
    private val choice: () -> SlowPhoneCaptions,
    private val openAudio: (callKey: String) -> NearAudioWriter?,
) {
    private class Call(var speed: CaptionSpeed) {
        var savingNear = false

        /** The user deleted the saved audio in this call: do not start again by itself. */
        var savingStopped = false
    }

    private val calls = ConcurrentHashMap<String, Call>()

    /** The saved own side of each call until its call row takes it over. */
    private val audio = ConcurrentHashMap<String, NearAudioLeg>()

    private val _plans = MutableStateFlow<Map<String, CaptionPlan>>(emptyMap())

    /** What really happens: SAVE_FOR_LATER only while audio is being saved. */
    val plans: StateFlow<Map<String, CaptionPlan>> = _plans.asStateFlow()

    val callKeys: Set<String> get() = calls.keys.toSet()

    /** The returned leg writes nothing until the pipeline starts saving. */
    fun begin(callKey: String, speed: CaptionSpeed): NearAudioLeg {
        calls[callKey] = Call(speed)
        val leg = NearAudioLeg { openAudio(callKey) }
        audio[callKey] = leg
        publish(callKey)
        return leg
    }

    /** What the pipeline of this call must do now; null when the call has no captions. */
    fun wanted(callKey: String): CaptionPlan? = calls[callKey]?.let(::plan)

    fun onNearSaving(callKey: String, saving: Boolean) {
        calls[callKey]?.savingNear = saving
        publish(callKey)
    }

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
        calls.values.forEach { it.savingStopped = false }
        callKeys.forEach(::publish)
    }

    /** The user deleted the saved audio: the calls of this moment save nothing more. */
    fun stopSaving() {
        calls.values.forEach { it.savingStopped = true }
        callKeys.forEach(::publish)
    }

    /** Captions ended. The audio stays for the call row, see [takeAudio]. */
    fun end(callKey: String) {
        calls.remove(callKey)
        publish(callKey)
    }

    /** The caller now owns the audio: it gives it to the call row or discards it. */
    fun takeAudio(callKey: String): NearAudioLeg? = audio.remove(callKey)

    fun unclaimedAudio(): Map<String, NearAudioLeg> = audio.toMap()

    /** Deletes what no call row took since [unclaimedAudio]. Uses the disk. */
    fun discardUnclaimed(unclaimed: Map<String, NearAudioLeg>) {
        unclaimed.forEach { (callKey, leg) -> if (audio.remove(callKey, leg)) leg.discard() }
    }

    private fun plan(call: Call): CaptionPlan {
        val plan = CaptionPlan.of(call.speed, choice())
        val stopped = call.savingStopped && plan.near == NearCaptions.SAVE_FOR_LATER
        return if (stopped) plan.copy(near = NearCaptions.NONE) else plan
    }

    private fun publish(callKey: String) {
        val call = calls[callKey]
        if (call == null) {
            _plans.update { it - callKey }
            return
        }
        val plan = plan(call)
        if (plan.near != NearCaptions.SAVE_FOR_LATER) call.savingNear = false
        val real = if (plan.near == NearCaptions.SAVE_FOR_LATER && !call.savingNear) {
            plan.copy(near = NearCaptions.NONE)
        } else {
            plan
        }
        _plans.update { it + (callKey to real) }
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
         * would be saved and shown as the user's own.
         */
        fun mayStart(callKey: String, active: UnifiedCallInfo?): Boolean = active == null || !active.isConference ||
            (active.callId != callKey && active.conferenceLegs.none { it.callId == callKey })

        /**
         * Whether captions, and with them saving, pause after a hold signal.
         * Either side can hold: a resume from one does not end the other's hold.
         */
        fun paused(signalHold: Boolean, call: UnifiedCallInfo?): Boolean =
            signalHold || call?.isOnHold == true
    }
}
