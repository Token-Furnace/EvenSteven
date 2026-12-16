package org.evensteven.phone.telecom

import org.evensteven.phone.model.CallPhase

// PendingIntent matching ignores extras. Include the per-call UUID in the identity.
internal fun cellularActionUri(id: String): String = "evensteven:cellular/$id"

internal enum class CellularAction { ANSWER, DECLINE, HANGUP }

internal fun <T : Any> dispatchCellularAction(
    calls: Collection<T>,
    requestedId: String?,
    action: CellularAction,
    primary: () -> T?,
    idOf: (T) -> String?,
    phaseOf: (T) -> CallPhase,
    stopGlyph: () -> Unit,
    stopRingback: () -> Unit,
    perform: (T, CellularAction) -> Unit,
) {
    // Only an intentional current-call control can omit the ID.
    val target = when {
        requestedId == null -> primary()
        requestedId.isBlank() -> null
        else -> calls.singleOrNull { idOf(it) == requestedId }
    } ?: return
    val phase = phaseOf(target)
    if (phase == CallPhase.ENDED || phase == CallPhase.DISCONNECTING) return
    if (action != CellularAction.HANGUP && phase != CallPhase.INCOMING) return
    // A hangup on a ringing call is a rejection. Never turn a stale rejection
    // into a disconnect if Telecom already accepted the call.
    val operation = if (phase == CallPhase.INCOMING && action == CellularAction.HANGUP) {
        CellularAction.DECLINE
    } else action
    if (phaseOf(target) != phase) return
    // Leave shared cues intact if Telecom refuses the action synchronously.
    if (runCatching { perform(target, operation) }.isFailure) return
    stopGlyph()
    if (operation != CellularAction.ANSWER) stopRingback()
}
