package org.evensteven.phone.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SipCallNotificationOwnershipTest {

    private val callA = "9df52fab-3da2-46ed-a3eb-1bcfd9ee0028"
    private val callB = "60775a75-1b65-428f-a197-9780715439ce"

    @Test
    fun staleEndForOlderCallDoesNotClearCurrentCallNotification() {
        // Stale hangup for ended call A delivered while call B is current.
        assertFalse(SipCallNotificationOwnership.mayClearSharedCallNotification(callB, callA))
    }

    @Test
    fun endingTheCurrentCallClearsItsNotification() {
        assertTrue(SipCallNotificationOwnership.mayClearSharedCallNotification(callB, callB))
    }

    @Test
    fun endWithNoCurrentCallStillCleansUpOrphans() {
        // Duplicate hangup after the call already ended, or a stale one while idle.
        assertTrue(SipCallNotificationOwnership.mayClearSharedCallNotification(null, callB))
        assertTrue(SipCallNotificationOwnership.mayClearSharedCallNotification(null, callA))
    }
}
