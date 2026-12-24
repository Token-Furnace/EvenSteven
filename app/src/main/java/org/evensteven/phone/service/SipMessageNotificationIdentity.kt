package org.evensteven.phone.service

/**
 * Identity for a SIP/voip.ms message notification (issue #1158).
 *
 * The thread key is the tag so two conversations never share a notification
 * slot; the numeric id is the full thread-key hash (same scheme as the SIM
 * carrier-text alert in smsRoleProof). The PendingIntent request code must
 * also be distinct per thread key because the open-conversation intent only
 * differs by [android.content.Intent] extras, which PendingIntent equality
 * ignores.
 *
 * Pure decision object: no Android framework types, unit-testable.
 */
data class SipMessageNotificationIdentity(
    val tag: String,
    val id: Int,
    val requestCode: Int
) {
    companion object {
        fun of(threadKey: String): SipMessageNotificationIdentity {
            val id = threadKey.hashCode()
            return SipMessageNotificationIdentity(
                tag = threadKey,
                id = id,
                requestCode = id
            )
        }

        /**
         * Pre-#1158 numeric id (no tag). Kept only so an upgrade can cancel a
         * notification that was posted by the old scheme.
         */
        fun legacyId(threadKey: String): Int = LEGACY_BASE_ID + (threadKey.hashCode() and LEGACY_MASK)

        private const val LEGACY_BASE_ID = 2000
        private const val LEGACY_MASK = 0x0FFF
    }
}
