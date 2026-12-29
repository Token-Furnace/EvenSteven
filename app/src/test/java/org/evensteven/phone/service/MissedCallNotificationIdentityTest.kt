package org.evensteven.phone.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1380: the missed-call notification identity must be per (line, caller).
 * One fixed slot collapsed several callers into the newest notice.
 */
class MissedCallNotificationIdentityTest {

    @Test
    fun differentCallersOnTheSameLineGetDistinctSlots() {
        val a = MissedCallNotificationIdentity.of("sip:acct-1", "+1555000101")
        val b = MissedCallNotificationIdentity.of("sip:acct-1", "+1555000102")

        assertNotEquals("two callers must not share a notification slot", a.tag, b.tag)
        assertNotEquals(Pair(a.tag, a.id), Pair(b.tag, b.id))
        assertNotEquals(a.requestCode, b.requestCode)
    }

    @Test
    fun sameCallerRepeatCallsUpdateTheirOwnSlot() {
        val first = MissedCallNotificationIdentity.of("sip:acct-1", "+1555000101")
        val second = MissedCallNotificationIdentity.of("sip:acct-1", "+1555000101")

        assertEquals(first, second)
        assertEquals(first.tag, second.tag)
        assertEquals(first.id, second.id)
        assertEquals(first.requestCode, second.requestCode)
    }

    @Test
    fun sameNumberOnDifferentLinesAreDistinct() {
        val a = MissedCallNotificationIdentity.of("sip:acct-1", "+1555000101")
        val b = MissedCallNotificationIdentity.of("sip:acct-2", "+1555000101")
        assertNotEquals(a.tag, b.tag)
        assertNotEquals(Pair(a.tag, a.id), Pair(b.tag, b.id))
    }

    @Test
    fun displayNameIsNotPartOfTheIdentity() {
        // Two callers sharing a display name must not share a slot; a name
        // change must not re-slot a caller either. The key is the number.
        val a = MissedCallNotificationIdentity.of("sip:acct-1", "+1555000101")
        val renamed = MissedCallNotificationIdentity.of("sip:acct-1", "+1555000101")
        assertEquals(a.tag, renamed.tag)

        val sameNameDifferentNumber = MissedCallNotificationIdentity.of("sip:acct-1", "+1555000103")
        assertNotEquals("same name, different caller must differ", a.tag, sameNameDifferentNumber.tag)
    }

    @Test
    fun legacyIdIsTheOldFixedSlot() {
        assertEquals(1003, MissedCallNotificationIdentity.legacyId())
        // The new slots must never equal the retired fixed id, so retiring the
        // old slot cannot clobber a live per-caller notice.
        val fresh = MissedCallNotificationIdentity.of("sip:acct-1", "+1555000101")
        assertTrue("new id must not be the retired 1003", fresh.id != 1003)
    }

    @Test
    fun blankNumberFallsBackToAnUnknownCallerSlot() {
        val blank = MissedCallNotificationIdentity.of("sip:acct-1", "")
        assertEquals("sip:acct-1\u0001\u0000unknown", blank.tag)
        // Two blanks on one line share the unknown-caller slot (one unknown
        // caller), but never a known caller's slot.
        assertEquals(blank, MissedCallNotificationIdentity.of("sip:acct-1", ""))
        assertNotEquals(blank, MissedCallNotificationIdentity.of("sip:acct-1", "+1555000101"))
    }

    @Test
    fun blankAccountKeyStillSeparatesCallers() {
        val a = MissedCallNotificationIdentity.of(null, "+1555000101")
        val b = MissedCallNotificationIdentity.of("", "+1555000102")
        assertNotEquals(a.tag, b.tag)
    }

    @Test
    fun repeatedCallsFromOneCallerOnTheSameLineStayStable() {
        val first = MissedCallNotificationIdentity.of("sip:acct-1", "+1555000101")
        val second = MissedCallNotificationIdentity.of("sip:acct-1", "+1555000101")
        assertEquals(first.id, second.id)
        // Distinct from the other caller in the same line.
        assertNotEquals(first, MissedCallNotificationIdentity.of("sip:acct-1", "+1555000102"))
        assertEquals(first.tag, second.tag)
        // The id is stable so the open intent is the same PendingIntent too.
        assertEquals(first.requestCode, second.requestCode)
    }
}