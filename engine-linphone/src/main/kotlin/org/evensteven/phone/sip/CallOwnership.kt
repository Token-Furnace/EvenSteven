package org.evensteven.phone.sip

/** Resolve before filtering ended calls. Removing a candidate first can make a
 * stale callback look like an unambiguous match for the remaining leg. */
internal fun <T : Any> Map<String, T>.resolveCall(
    event: T,
    pointer: (T) -> Long,
    dialog: (T) -> String?,
    sameEndpoint: (T, T) -> Boolean
): String? {
    entries.firstOrNull { it.value === event }?.let { return it.key }
    val address = pointer(event)
    val id = dialog(event)?.takeIf { it.isNotBlank() }
    if (address != 0L) {
        val match = entries.singleOrNull { pointer(it.value) == address } ?: return null
        // A native address may be reused after release. Reject conflicting dialogs.
        val stored = dialog(match.value)?.takeIf { it.isNotBlank() }
        return match.key.takeIf { id == null || stored == null || id == stored }
    }

    // Without a native handle, require a unique complete SIP match on both sides.
    if (id == null) return null
    return entries.singleOrNull {
        pointer(it.value) == 0L && dialog(it.value) == id && sameEndpoint(it.value, event)
    }?.key
}

/**
 * Issue #1371: is [event] provably the same logical call as [key]?
 *
 * `resolveCall` can return a key for an event that is not provably the same
 * call: a blank/null Call-ID with a reused native pointer matches any stored
 * leg, and a pointerless leg only matches when the Call-ID happens to be
 * equal. Dropping such an event as "the same call" is exactly the #1371 loss:
 * a second incoming call from the same endpoint never reaches
 * `onIncomingCall`, so the coordinator never records the missed call.
 *
 * Same logical call requires an identical object, or a non-blank Call-ID that
 * matches, a non-zero matching native pointer and the same endpoint. A blank
 * Call-ID on either side is ambiguous and is treated as a SECOND call so the
 * engine can report the refusal instead of dropping it.
 */
internal enum class IncomingCallOwnership { SAME_CALL, SECOND_CALL }

internal fun <T : Any> Map<String, T>.incomingCallOwnership(
    event: T,
    key: String,
    pointer: (T) -> Long,
    dialog: (T) -> String?,
    sameEndpoint: (T, T) -> Boolean
): IncomingCallOwnership {
    val stored = this[key] ?: return IncomingCallOwnership.SECOND_CALL
    if (stored === event) return IncomingCallOwnership.SAME_CALL
    val eventDialog = dialog(event)?.takeIf { it.isNotBlank() }
    val storedDialog = dialog(stored)?.takeIf { it.isNotBlank() }
    val samePointer = pointer(event) != 0L && pointer(stored) == pointer(event)
    val sameDialog = eventDialog != null && eventDialog == storedDialog
    return if (samePointer && sameDialog && sameEndpoint(stored, event)) {
        IncomingCallOwnership.SAME_CALL
    } else {
        IncomingCallOwnership.SECOND_CALL
    }
}
