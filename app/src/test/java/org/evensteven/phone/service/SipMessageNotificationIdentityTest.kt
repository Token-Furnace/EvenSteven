package org.evensteven.phone.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Issue #1158: two conversations must not share one SIP/voip.ms message
 * notification or one open-conversation PendingIntent.
 *
 * Old scheme (pre-fix): notifId = 2000 + (threadKey.hashCode() and 0x0FFF)
 * and the same value was used as the PendingIntent request code, with no tag.
 * That collapses 2^32 hash values into 4096 slots, so distinct threads collide.
 */
class SipMessageNotificationIdentityTest {

    /**
     * Deterministic colliding pair found by brute force over "sip:<n>" keys
     * using Java String.hashCode() (same as Kotlin/JVM):
     *   "sip:100".hashCode() = 2094979921, legacyId = 2000 + (2094979921 and 0x0FFF) = 4897
     *   "sip:584".hashCode() = 2094984017, legacyId = 2000 + (2094984017 and 0x0FFF) = 4897
     * They share the old numeric id but are different conversations.
     */
    private val threadA = "sip:100"
    private val threadB = "sip:584"

    @Test
    fun collidingThreadKeys_shareLegacyId_butProduceDistinctIdentityAfterFix() {
        // Confirm the pair really collides under the old scheme (the regression precondition).
        val legacyA = SipMessageNotificationIdentity.legacyId(threadA)
        val legacyB = SipMessageNotificationIdentity.legacyId(threadB)
        assertEquals("test precondition: pair must collide under old scheme", legacyA, legacyB)
        assertEquals(4897, legacyA)

        val a = SipMessageNotificationIdentity.of(threadA)
        val b = SipMessageNotificationIdentity.of(threadB)

        // Tag is the thread key: notifications are namespaced per conversation.
        assertEquals(threadA, a.tag)
        assertEquals(threadB, b.tag)
        assertNotEquals(a.tag, b.tag)

        // The (tag, id) pair that is passed to NotificationManager.notify/cancel is distinct.
        assertNotEquals(
            "colliding threads must not share a notification slot",
            Pair(a.tag, a.id),
            Pair(b.tag, b.id)
        )

        // The PendingIntent request code is distinct too, so a tap cannot open the wrong conversation.
        assertNotEquals(
            "colliding threads must not share a PendingIntent request code",
            a.requestCode,
            b.requestCode
        )
    }

    @Test
    fun sameThreadKey_producesStableIdentity_repostReplacesOwnNotificationOnly() {
        val first = SipMessageNotificationIdentity.of(threadA)
        val second = SipMessageNotificationIdentity.of(threadA)

        assertEquals(first, second)
        assertEquals(first.tag, second.tag)
        assertEquals(first.id, second.id)
        assertEquals(first.requestCode, second.requestCode)
    }

    @Test
    fun cancelOnOpenForOneCollidingThreadKey_targetsOnlyThatThread() {
        // Cancel is addressed by (tag, id) of the opened thread. With the fix the
        // tag is the thread key, so cancelling thread A cannot match thread B's
        // notification even though their legacy numeric ids collide.
        val a = SipMessageNotificationIdentity.of(threadA)
        val b = SipMessageNotificationIdentity.of(threadB)

        // The cancel this code issues for thread A.
        val cancelTag = a.tag
        val cancelId = a.id

        val wouldCancelA = cancelTag == a.tag && cancelId == a.id
        val wouldCancelB = cancelTag == b.tag && cancelId == b.id

        assertEquals(true, wouldCancelA)
        assertEquals(false, wouldCancelB)

        // And the legacy cleanup for thread A also does not target B's new identity.
        val legacyCleanupA = SipMessageNotificationIdentity.legacyId(threadA)
        assertNotEquals(Pair(b.tag, b.id), Pair(null as String?, legacyCleanupA))
    }
}
