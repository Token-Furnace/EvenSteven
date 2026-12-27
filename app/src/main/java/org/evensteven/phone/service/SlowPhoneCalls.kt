package org.evensteven.phone.service

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.evensteven.phone.model.CaptionPlan
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.model.NearCaptions
import org.evensteven.phone.model.SlowPhoneCaptions
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.sip.PcmTapDirection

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

    /** CPU route: what the temperature allows, for all calls. */
    var heat: CaptionHeat = CaptionHeat.NONE
        private set

    /** True when [value] is new; the plans follow it. */
    fun onHeat(value: CaptionHeat): Boolean {
        if (value == heat) return false
        heat = value
        callKeys.forEach(::publish)
        return true
    }

    /** The sides [callKey] would have if the phone were cool: lost to heat, not by choice. */
    fun heatOff(callKey: String): Set<PcmTapDirection> {
        val call = calls[callKey] ?: return emptySet()
        val cool = CaptionPlan.of(call.speed, choice())
        val now = heat.limit(cool)
        return buildSet {
            if (cool.far && !now.far) add(PcmTapDirection.FAR)
            if (cool.near == NearCaptions.LIVE && now.near != NearCaptions.LIVE) add(PcmTapDirection.NEAR)
        }
    }

    fun begin(callKey: String) {
        calls[callKey] = Call(CaptionSpeed.UNKNOWN)
        publish(callKey)
    }

    /** What the pipeline of this call must do now; null when the call has no captions. */
    fun wanted(callKey: String): CaptionPlan? = calls[callKey]?.let(::plan)

    /** SLOW for this call only. False when the call was already captioned as on a slow phone. */
    fun onFellBehind(callKey: String): Boolean {
        val call = calls[callKey] ?: return false
        val first = call.speed != CaptionSpeed.SLOW
        call.speed = CaptionSpeed.SLOW
        publish(callKey)
        return first
    }

    /** A new answer also counts for the calls of this moment. */
    fun onChoiceChanged() {
        callKeys.forEach(::publish)
    }

    /** Captions ended. */
    fun end(callKey: String) {
        calls.remove(callKey)
        publish(callKey)
    }

    private fun plan(call: Call): CaptionPlan = heat.limit(CaptionPlan.of(call.speed, choice()))

    private fun publish(callKey: String) {
        val call = calls[callKey]
        if (call == null) {
            _plans.update { it - callKey }
            return
        }
        _plans.update { it + (callKey to plan(call)) }
    }

    companion object {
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
