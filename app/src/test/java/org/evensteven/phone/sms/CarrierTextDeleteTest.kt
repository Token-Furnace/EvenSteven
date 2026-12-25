package org.evensteven.phone.sms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #1014: deleting SIM texts removes exactly those rows, or says it could not. */
class CarrierTextDeleteTest {

    private class FakeStore : CarrierTextStore {
        var held = true
        val sms = mutableMapOf(1L to "carrier:1|a", 2L to "carrier:1|b", 3L to "carrier:2|a", 4L to "carrier:1|a")
        val mms = mutableMapOf(1L to "carrier:1|a", 9L to "carrier:1|b")
        val stuck = mutableSetOf<Long>()
        var unreadableMms = false
        var privateOk = true
        val forgotten = mutableListOf<Pair<String?, Set<Long>>>()
        var rowsWhenForgetting = emptySet<Long>()
        var clearedOk = true
        var cardsOk = true
        val cardRows = mutableListOf<Set<Long>>()
        val alertsDropped = mutableListOf<String>()
        val reportsDropped = mutableListOf<Long>()
        val cards = mutableSetOf("mms:1:known")
        val blockedDeletes = mutableListOf<Long?>()

        override fun roleHeld() = held
        override fun rows(mms: Boolean): Map<Long, String>? =
            if (mms) this.mms.toMap().takeUnless { unreadableMms } else sms.toMap()
        override fun delete(mms: Boolean, ids: Collection<Long>) {
            (if (mms) this.mms else sms).keys.removeAll(ids.filter { it !in stuck }.toSet())
        }
        override fun forgetPrivate(threadKey: String?, smsIds: Set<Long>): Boolean {
            rowsWhenForgetting = sms.keys.toSet()
            forgotten += threadKey to smsIds
            return privateOk
        }
        override fun forgetMmsCards(mmsIds: Set<Long>): Boolean {
            assertTrue("the rows hold the link to the cards", mms.keys.containsAll(mmsIds))
            cardRows += mmsIds.toSet()
            return cardsOk
        }
        override fun cleared(threads: Set<String>, smsIds: Set<Long>): Boolean {
            alertsDropped += threads
            reportsDropped += smsIds
            return clearedOk
        }
        override fun deleteMmsCards(threadKey: String): Boolean = cards.remove(threadKey)
        override fun deleteBlocked(id: Long?): Boolean {
            blockedDeletes += id
            return true
        }
    }

    private val store = FakeStore()
    private val delete = CarrierTextDelete(store)

    @Test
    fun theDialogCountIsExactlyWhatADeleteRemoves() {
        assertEquals(3, delete.size("carrier:1|a"))
        store.unreadableMms = true
        assertEquals(null, delete.size("carrier:1|a"))
    }

    @Test
    fun aThreadLosesItsOwnRowsInBothTablesAndNoOthers() {
        assertTrue(delete.thread("carrier:1|a"))
        assertEquals(setOf(2L, 3L), store.sms.keys)
        assertEquals(setOf(9L), store.mms.keys)
        assertEquals(listOf<Pair<String?, Set<Long>>>("carrier:1|a" to setOf(1L, 4L)), store.forgotten)
    }

    @Test
    fun aRowThatStaysIsAFailureAndKeepsItsReports() {
        store.stuck += 4L
        assertFalse(delete.thread("carrier:1|a"))
        assertEquals(listOf(1L), store.reportsDropped)
        assertFalse(delete.message("carrier:4"))
        assertEquals(listOf(1L), store.reportsDropped)
    }

    @Test
    fun anUnreadableTableIsAFailureThatTouchesNothing() {
        store.unreadableMms = true
        assertFalse(delete.thread("carrier:1|a"))
        assertFalse(delete.message("mms:9:0"))
        assertEquals(4, store.sms.size)
        assertTrue(store.forgotten.isEmpty())
    }

    @Test
    fun aPrivateCopyThatStaysIsAFailureAndTheTextStaysVisibleForARetry() {
        store.privateOk = false
        assertFalse(delete.thread("carrier:1|a"))
        assertFalse(delete.message("carrier:2"))
        assertEquals(4, store.sms.size)
        assertEquals(2, store.mms.size)
        store.privateOk = true
        assertTrue(delete.message("carrier:2"))
        assertEquals(setOf(1L, 3L, 4L), store.sms.keys)
    }

    @Test
    fun thePrivateCopyGoesWhileTheRowCanStillIdentifyIt() {
        assertTrue(delete.message("carrier:2"))
        assertEquals(listOf<Pair<String?, Set<Long>>>(null to setOf(2L)), store.forgotten)
        assertTrue(2L in store.rowsWhenForgetting)
    }

    @Test
    fun theAlertOfADeletedTextLeavesTheShade() {
        assertTrue(delete.message("carrier:2"))
        assertTrue(delete.message("mms:1:0"))
        assertTrue(delete.thread("carrier:2|a"))
        assertEquals(listOf("carrier:1|b", "carrier:1|a", "carrier:2|a"), store.alertsDropped)
    }

    @Test
    fun aCleanupThatFailsIsNotCalledDone() {
        store.clearedOk = false
        assertFalse(delete.message("carrier:2"))
        assertFalse(delete.thread("carrier:1|a"))
    }

    @Test
    fun aTextThatIsAlreadyGoneStillLosesItsCopy() {
        assertTrue(delete.message("carrier:77"))
        assertEquals(listOf<Pair<String?, Set<Long>>>(null to setOf(77L)), store.forgotten)
    }

    @Test
    fun anMmsCardThreadIsDeletedFromTheCards() {
        assertTrue(delete.thread("mms:1:known"))
        assertFalse(delete.thread("mms:1:known"))
        assertEquals(4, store.sms.size)
    }

    @Test
    fun aDeletedPictureMessageTakesItsCardAlong() {
        assertTrue(delete.message("mms:9:0"))
        assertTrue(delete.thread("carrier:1|a"))
        assertTrue(delete.thread("carrier:2|a"))
        assertEquals(listOf(setOf(9L), setOf(1L)), store.cardRows)
    }

    @Test
    fun aCardThatStaysIsAFailureAndThePictureStaysVisibleForARetry() {
        store.cardsOk = false
        assertFalse(delete.message("mms:9:0"))
        assertFalse(delete.thread("carrier:1|a"))
        assertEquals(setOf(1L, 9L), store.mms.keys)
        assertEquals(4, store.sms.size)
    }

    @Test
    fun nothingIsTouchedWithoutTheSmsRole() {
        store.held = false
        assertFalse(delete.thread("carrier:1|a"))
        assertFalse(delete.message("carrier:1"))
        assertFalse(delete.thread("carrier:blocked"))
        assertEquals(4, store.sms.size)
        assertTrue(store.forgotten.isEmpty() && store.blockedDeletes.isEmpty())
    }

    @Test
    fun oneMessageIsOneRow() {
        assertTrue(delete.message("carrier:2"))
        assertEquals(setOf(1L, 3L, 4L), store.sms.keys)
        assertTrue(delete.message("mms:9:pending"))
        assertEquals(setOf(1L), store.mms.keys)
        assertEquals(setOf(1L, 3L, 4L), store.sms.keys)
    }

    @Test
    fun theBlockedFolderIsDeletedFromItsOwnStore() {
        assertTrue(delete.thread("carrier:blocked"))
        assertTrue(delete.message("blocked:7"))
        assertEquals(listOf(null, 7L), store.blockedDeletes)
        assertEquals(4, store.sms.size)
    }

    @Test
    fun whatCannotBeDeletedIsNeverCalledDeleted() {
        assertFalse(delete.thread("mms:1:x"))
        assertFalse(delete.thread("sip:x"))
        assertFalse(delete.message("sip-id"))
        assertFalse(delete.message("carrier:x"))
    }
}
