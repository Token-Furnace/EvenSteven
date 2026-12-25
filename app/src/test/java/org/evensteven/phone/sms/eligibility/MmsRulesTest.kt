package org.evensteven.phone.sms.eligibility

import org.evensteven.phone.data.CarrierSmsHistoryMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Decisions behind live group and picture messages (#42, #450). */
class MmsRulesTest {
    private val ann = "+1 212-555-0101"
    private val bob = "2125550102"
    private val me = "12125550199"

    @Test
    fun receivedGroupKeepsEveryoneButUs() {
        assertEquals(
            listOf(ann, bob, "bob@example.com"),
            MmsRules.participants(ann, listOf("+12125550199", bob), listOf("bob@example.com", "+12125550102"), me),
        )
    }

    @Test
    fun ownNumberNeverBecomesAParticipant() {
        // Unknown, or not the number the message was addressed to: we cannot tell who we are.
        for (own in listOf(null, "", "2125550177")) {
            assertEquals(listOf(ann), MmsRules.participants(ann, listOf(me, bob), emptyList(), own))
        }
        assertEquals(listOf(ann), MmsRules.participants(ann, listOf(me), emptyList(), me))
        assertEquals(listOf(ann), MmsRules.participants(ann, emptyList(), emptyList(), me))
    }

    @Test
    fun ownNumberIsLearnedFromMessagesToUsAlone() {
        val single = MmsRules.People(ann, listOf(me), emptyList())
        val blindCopy = MmsRules.People(ann, listOf(bob), emptyList())
        val group = MmsRules.People(ann, listOf(bob, me), emptyList())
        assertEquals("2125550199", MmsRules.inferOwn(listOf(blindCopy, single, single, group)))
        assertNull(MmsRules.inferOwn(listOf(group)))
        assertNull("one vote may be a blind copy", MmsRules.inferOwn(listOf(blindCopy, group)))
        assertNull("a tie is no answer", MmsRules.inferOwn(listOf(blindCopy, blindCopy, single, single)))
        val fromBob = MmsRules.People(bob, listOf(me), emptyList())
        assertEquals("who writes to us is not us", "2125550199", MmsRules.inferOwn(listOf(blindCopy, blindCopy, blindCopy, single, fromBob)))
        val toItself = MmsRules.People(bob, listOf(bob), emptyList())
        assertNull("blind copies of a message its sender addressed to itself", MmsRules.inferOwn(listOf(toItself, toItself)))
    }

    @Test
    fun anOldNumberOnTheSimDoesNotHideTheGroup() {
        val to = listOf(me, bob)
        assertEquals(me, MmsRules.ownAmong(to, listOf("2125550177", me)))
        assertEquals("+12125550199", MmsRules.ownAmong(to, listOf("+12125550199", bob)))
        assertNull(MmsRules.ownAmong(to, listOf("2125550177", "")))
    }

    @Test
    fun receivedAndSentGroupMessagesShareOneThread() {
        val received = MmsRules.participants(bob, listOf(me, ann), emptyList(), me)
        val sent = MmsRules.sentTo(listOf(ann, bob, me), me)
        fun key(p: List<String>) = CarrierSmsHistoryMapper.carrierThreadKey(3, p.joinToString(";"))
        assertEquals(key(sent), key(received))
        assertEquals(listOf(me), MmsRules.sentTo(listOf(me), me))
    }

    @Test
    fun recipientsAreSplitAndCountedOnce() {
        assertEquals(listOf(ann, bob), MmsRules.recipients("$ann; $bob;2125550101;"))
        assertEquals(1, MmsRules.recipients(ann).size)
    }

    @Test
    fun hiddenSenderCannotBeWrittenTo() {
        assertFalse(MmsRules.canReceive(MmsRules.UNKNOWN_SENDER))
        assertFalse(MmsRules.canReceive("Unknown"))
        assertTrue(MmsRules.canReceive(ann))
        assertTrue(MmsRules.canReceive("bob@example.com"))
    }

    @Test
    fun secondCopyOfADownloadIsRecognised() {
        val plain = listOf(MmsRules.Stored("t1", null)); val named = listOf(MmsRules.Stored("t1", "m1"))
        assertFalse(MmsRules.isRepeat(emptyList(), "t1", "m1"))
        assertFalse(MmsRules.isRepeat(emptyList(), null, null))
        assertTrue(MmsRules.isRepeat(plain, "t1", null))
        assertTrue("the waiting row is gone: the first copy replaced it", MmsRules.isRepeat(plain, null, null))
        assertFalse("another transaction is another message", MmsRules.isRepeat(plain, "t2", null))
        assertTrue("stored before Message-IDs were kept", MmsRules.isRepeat(plain, "t1", "m1"))
        assertTrue("same message announced again under a new transaction", MmsRules.isRepeat(named, "t2", "m1"))
        assertFalse("reused transaction and location, other message", MmsRules.isRepeat(named, "t1", "m2"))
        assertFalse(MmsRules.isRepeat(named, null, "m2"))
    }

    @Test
    fun aMessageAnnouncedTwiceAlertsOnce() {
        val first = listOf(MmsRules.Stored("t1", "m1"))
        assertTrue(MmsRules.isRepeat(first, "t2", "m1"))
        assertFalse("second announcement, already alerted", MmsRules.alertStillOwed(first, "t2"))
        assertTrue("process died between store and alert", MmsRules.alertStillOwed(first, "t1"))
        assertFalse("the waiting row is gone: alerted", MmsRules.alertStillOwed(first, null))
    }

    @Test
    fun aGroupWithoutOurNumberIsReportedAsUnresolved() {
        assertTrue(MmsRules.groupUnresolved(listOf(me, bob), emptyList(), null))
        assertTrue(MmsRules.groupUnresolved(listOf(me), listOf(bob), null))
        assertFalse(MmsRules.groupUnresolved(listOf(me, bob), emptyList(), me))
        assertFalse("one-to-one", MmsRules.groupUnresolved(listOf(me), emptyList(), null))
        assertFalse("listed twice is still one person", MmsRules.groupUnresolved(listOf(me), listOf(me), null))
        assertFalse(MmsRules.groupUnresolved(emptyList(), emptyList(), null))
    }

    @Test
    fun onlyADefiniteFailureMayBeSentAgain() {
        assertTrue(MmsRules.mayResend(5, 128, null))
        assertTrue(MmsRules.mayResend(5, 128, 0xE0))
        assertFalse("not confirmed may have gone out", MmsRules.mayResend(5, 128, -1))
        assertFalse("already on its way", MmsRules.mayResend(4, 128, null))
        assertFalse("sent", MmsRules.mayResend(2, 128, 0x80))
        assertFalse("a received row", MmsRules.mayResend(5, 132, null))
    }

    @Test
    fun outboxRowsWithoutAResultAreAbandonedAfterRestartOrTimeout() {
        val now = 10_000_000L
        val started = mapOf(2L to now - 60_000, 3L to now - MmsRules.RESULT_WINDOW_MS)
        assertEquals(listOf(1L, 3L), MmsRules.abandoned(listOf(1L, 2L, 3L), started, now))
        assertEquals(listOf(2L), MmsRules.abandoned(listOf(2L), emptyMap(), now))
    }

    @Test
    fun bigPicturesAreSampledSoTheDecodedSizeStaysBounded() {
        for ((w, h) in listOf(12_000 to 9_000, 4_000 to 3_000, 1_601 to 10, 100 to 65_000)) {
            assertTrue(maxOf(w, h) / MmsRules.sampleSize(w, h) <= 1600)
        }
        assertEquals(1, MmsRules.sampleSize(1600, 1200))
    }

    @Test
    fun pictureGetsSmallerWhenLowQualityIsNotEnough() {
        val tried = mutableListOf<Pair<Int, Int>>()
        fun fit(cap: Int, long: Int) = MmsRules.fit(cap, long) { edge ->
            { q -> tried += edge to q; ByteArray(edge * q) }
        }
        assertEquals("quality first at full size", 1600 * 50, fit(1600 * 50, 1600)!!.size)
        tried.clear()
        assertEquals("next size down that fits, at its best quality", 1200 * 30, fit(800 * 50, 1500)!!.size)
        assertEquals("starts at the real size", 1500 to 85, tried.first())
        tried.clear()
        assertEquals("then smaller again", 800 * 30, fit(1200 * 30 - 1, 1500)!!.size)
        tried.clear()
        assertEquals(400 * 30, fit(400 * 30, 400)!!.size)
        assertTrue("never enlarged", tried.all { it.first <= 400 })
        assertNull(fit(10, 1600))
    }

    @Test
    fun aMessageDeletedWhileItDownloadsStaysDeletedButAnUnreadableStoreDropsNothing() {
        assertTrue(MmsRules.deletedMeanwhile(5, waitingRowGone = true, stored = emptyList(), messageId = "m"))
        assertFalse(MmsRules.deletedMeanwhile(5, waitingRowGone = false, stored = emptyList(), messageId = "m"))
        assertFalse(MmsRules.deletedMeanwhile(5, waitingRowGone = true, stored = null, messageId = "m"))
        assertFalse("its own first copy", MmsRules.deletedMeanwhile(5, waitingRowGone = true, stored = listOf(MmsRules.Stored("t", "m")), messageId = "m"))
        assertTrue("an older message at a reused location", MmsRules.deletedMeanwhile(5, waitingRowGone = true, stored = listOf(MmsRules.Stored("t", "old")), messageId = "m"))
    }

    @Test
    fun aMessageWhoseWaitingRowWasNeverWrittenIsNotTakenForDeleted() {
        assertFalse(MmsRules.deletedMeanwhile(-1, waitingRowGone = true, stored = emptyList(), messageId = "m"))
    }
}
