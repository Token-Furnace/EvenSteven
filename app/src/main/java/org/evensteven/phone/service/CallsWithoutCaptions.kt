package org.evensteven.phone.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.evensteven.phone.model.NoCaptionsReason

/**
 * Why a call has no captions, kept per call (#1302). The speech process serves
 * one call at a time and a call on hold keeps it, so a second call gets none.
 * The report comes while that call is still in the background: without this
 * memory the call screen would stay empty once the call comes to the front.
 */
internal class CallsWithoutCaptions {
    private val _reasons = MutableStateFlow<Map<String, NoCaptionsReason>>(emptyMap())
    val reasons: StateFlow<Map<String, NoCaptionsReason>> = _reasons.asStateFlow()

    /** [callKey] found no engine; [captioning] are the calls whose captions run now. */
    fun onNoEngine(callKey: String, captioning: Set<String>) = _reasons.update { now ->
        val inUse = (captioning - now.keys - callKey).isNotEmpty()
        now + (callKey to if (inUse) NoCaptionsReason.USED_BY_HELD_CALL else NoCaptionsReason.NO_ENGINE)
    }

    /** Words arrive after all. */
    fun onCaptions(callKey: String) = _reasons.update { it - callKey }

    /** [callKey] ended: a call that waited for its captions still has none, but no call holds them now. */
    fun onEnded(callKey: String, captioning: Set<String>) = _reasons.update { now ->
        val rest = now - callKey
        if ((captioning - rest.keys - callKey).isNotEmpty()) return@update rest
        rest.mapValues { (_, reason) ->
            if (reason == NoCaptionsReason.USED_BY_HELD_CALL) NoCaptionsReason.NONE_THIS_CALL else reason
        }
    }
}
