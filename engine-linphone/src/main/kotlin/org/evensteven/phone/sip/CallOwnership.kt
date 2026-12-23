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
