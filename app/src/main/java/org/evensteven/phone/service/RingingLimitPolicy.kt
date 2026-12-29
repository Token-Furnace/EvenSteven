package org.evensteven.phone.service

import org.evensteven.phone.model.CallPhase

/** Pure eligibility check for the outgoing no-answer ringing watchdog. */
internal fun shouldFireRingingLimit(
    isIncoming: Boolean,
    connectedAtMs: Long,
    phase: CallPhase,
    earlyMediaFlowing: Boolean,
): Boolean {
    if (isIncoming || connectedAtMs > 0L || earlyMediaFlowing) return false
    return phase != CallPhase.ACTIVE &&
        phase != CallPhase.ON_HOLD &&
        phase != CallPhase.ENDED &&
        phase != CallPhase.IDLE &&
        phase != CallPhase.DISCONNECTING
}

/** One-shot carry marker for ends that do not have a registered connection. */
internal class FiredRingingLimitKeys {
    private val keys = mutableSetOf<String>()

    fun add(callId: String) {
        keys.add(callId)
    }

    fun remove(callId: String) {
        keys.remove(callId)
    }

    fun consume(callId: String): Boolean = keys.remove(callId)
}
