package org.evensteven.phone.push

/**
 * Pure wake classification for UnifiedPush broadcasts.
 *
 * Kept free of Android types so it can move to :feature-push without a receiver/context dependency.
 * [WAKE_CALL] and [WAKE_MESSAGE] both wake the same notification manager callback in the current
 * receiver; the distinction is carried for callers that later need to choose a handler.
 */
enum class PushWakeDecision {
    WAKE_CALL,
    WAKE_MESSAGE,
    IGNORE;

    companion object {
        private const val KIND_CALL = "call"
        private const val KIND_MESSAGE = "message"

        /**
         * Classifies a UnifiedPush broadcast using only parsed fields.
         *
         * Current UnifiedPush extras expose only the broadcast action, so [event] and
         * [messageClass] default to null and every MESSAGE broadcast becomes [WAKE_MESSAGE].
         * Unknown or missing action/kind values are ignored.
         */
        fun decide(
            action: String?,
            event: String? = null,
            messageClass: String? = null
        ): PushWakeDecision {
            if (action != UnifiedPushProtocol.ACTION_MESSAGE) return IGNORE
            val kind = normalized(messageClass) ?: normalized(event)
            return when (kind) {
                null, "", KIND_MESSAGE -> WAKE_MESSAGE
                KIND_CALL -> WAKE_CALL
                else -> IGNORE
            }
        }

        private fun normalized(raw: String?): String? =
            raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    }
}
