package org.evensteven.phone.service

/**
 * Identity for a SIP missed-call notification (issue #1380).
 *
 * One fixed notification id made every missed call replace the previous
 * notice, so the notification showed only the newest caller. The identity is
 * the tag the notice is posted under plus a numeric id; two callers get two
 * slots, and a second missed call from the same caller updates that caller's
 * own slot instead of everyone else's.
 *
 * The key is the line's account key (when known) plus the caller's number —
 * never the display name: a name can repeat or change, a number is the
 * caller. A blank account key (legacy/unknown line) still keys on the number.
 * The tag is the whole key and the numeric id is its hash; because the
 * notification slot is (tag, id), distinct tags stay distinct even if two
 * hashes collide (same scheme as #1158 message threads).
 *
 * Pure decision object: no Android framework types, unit-testable.
 */
data class MissedCallNotificationIdentity(
    val tag: String,
    val id: Int,
    val requestCode: Int
) {
    companion object {
        /**
         * The slot for one missed call on one line. [callerNumber] is the
         * caller's number (not the display name); pass the same number for
         * repeat calls from that caller so their own notice is replaced.
         */
        fun of(accountKey: String?, callerNumber: String): MissedCallNotificationIdentity {
            val number = callerNumber.ifBlank { UNKNOWN_CALLER }
            val key = if (accountKey.isNullOrBlank()) number else "$accountKey\u0001$number"
            val id = key.hashCode()
            return MissedCallNotificationIdentity(tag = key, id = id, requestCode = id)
        }

        /**
         * Pre-#1380 numeric id (no tag). Kept only so an upgrade can cancel a
         * notification that was posted by the old single-slot scheme.
         */
        fun legacyId(): Int = LEGACY_ID

        private const val LEGACY_ID = 1003
        private const val UNKNOWN_CALLER = "\u0000unknown"
    }
}