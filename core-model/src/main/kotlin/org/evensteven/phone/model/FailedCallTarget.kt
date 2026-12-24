package org.evensteven.phone.model

/**
 * What "Call again" (#833) needs to repeat a failed call: the same number on the
 * same line. Kept with the failure itself and never looked up in Recents, where
 * the newest entry may be a different call.
 */
data class FailedCallTarget(
    val number: String,
    val lineId: CallLineId,
    val displayName: String,
    val withVideo: Boolean,
) {
    /** Never prints the number or name, so the target cannot leak into a log. */
    override fun toString(): String = "FailedCallTarget(withVideo=$withVideo)"

    companion object {
        /** Null when the number or the line is unknown: then nothing can be repeated exactly. */
        fun of(number: String, lineId: CallLineId?, displayName: String, withVideo: Boolean): FailedCallTarget? =
            if (lineId == null || number.isBlank()) null
            else FailedCallTarget(number, lineId, displayName.ifBlank { number }, withVideo)
    }
}
