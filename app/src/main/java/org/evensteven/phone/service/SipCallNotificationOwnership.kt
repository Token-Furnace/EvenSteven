package org.evensteven.phone.service

/**
 * Ownership rule for the single shared SIP call notification / foreground-service slot.
 *
 * The app shows at most one SIP call at a time, and its ongoing-call notification and the
 * foreground service's notification ownership belong to that current call. Ending a call
 * that is no longer current (a stale or duplicate hangup/decline for an already-ended call,
 * delivered while a newer call is up) must not tear that shared state down.
 */
internal object SipCallNotificationOwnership {

    /**
     * True when ending [endingCallKey] may clear the shared call notification: either no SIP
     * call is current (orphan cleanup stays allowed) or the ending call is the current one.
     */
    fun mayClearSharedCallNotification(currentCallId: String?, endingCallKey: String): Boolean =
        currentCallId == null || currentCallId == endingCallKey
}
