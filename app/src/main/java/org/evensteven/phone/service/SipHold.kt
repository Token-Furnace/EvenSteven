package org.evensteven.phone.service

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.UnifiedCallInfo

/** A native callback can end or replace the call before the command returns. */
internal inline fun acceptedSipHold(
    callId: String,
    hold: Boolean,
    current: () -> UnifiedCallInfo?,
    request: () -> Boolean,
): UnifiedCallInfo? {
    val before = current() ?: return null
    // SipCallTransitions.hold authorizes only ACTIVE/ON_HOLD; never reach the engine otherwise.
    if (before.callId != callId || SipCallTransitions.hold(before, callId, hold) == null ||
        !request() || current() !== before
    ) return null
    return before.copy(
        isOnHold = hold,
        phase = if (hold) CallPhase.ON_HOLD else CallPhase.ACTIVE,
    )
}
