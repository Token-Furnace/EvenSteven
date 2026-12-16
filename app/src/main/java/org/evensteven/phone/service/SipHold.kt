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
    if (before.callId != callId || !request() || current() !== before) return null
    return before.copy(
        isOnHold = hold,
        phase = if (hold) CallPhase.ON_HOLD else CallPhase.ACTIVE,
    )
}
