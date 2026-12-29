package org.evensteven.phone.voicemail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Production dispatch of the read-only provisioning-verification binding, consent and recreation. */
class ProvisioningVerificationTest {

    private class FakePersist(var stored: Boolean = false) : VerificationPersist {
        val writes = mutableListOf<Boolean>()
        override fun pending(): Boolean = stored
        override fun setPending(pending: Boolean) {
            stored = pending
            writes += pending
        }
    }

    private class FakeSession : VoicemailMailboxSession {
        val seen = mutableListOf<Long>()
        var openedReadOnly = 0
        var opened = 0
        override fun openReadOnly(): Long {
            openedReadOnly++
            return 42L
        }
        override fun open(): Long {
            opened++
            return 42L
        }
        override fun markSeen(uid: Long) {
            seen += uid
        }
    }

    private fun heard(uid: Long, heardNotSent: Boolean = true) = SavedVoicemail(
        uid = uid, caller = null, receivedAtMs = 0L, durationSeconds = 0, heard = false,
        heardNotSent = heardNotSent, audioFile = null,
    )

    @Test fun consentPauseRecreationKeepsRetryReadOnlyUntilCleanListing() {
        val persist = FakePersist()
        val first = ProvisioningVerification(persist)
        first.provisioningEntry() // turnOn
        first.provisioningEntry() // Ready STATUS dispatch, credentials saved
        assertEquals(ListingMode.READ_ONLY, first.listing())
        // The listing fails without encryption; the process is recreated before Accept.
        val recreated = ProvisioningVerification(persist)
        assertEquals("binding survived recreation", ListingMode.READ_ONLY, recreated.listing())
        recreated.provisioningEntry() // Accept: cleartext-consent retry entry
        assertEquals("consent retry read-only until clean", ListingMode.READ_ONLY, recreated.listing())
        recreated.cleanListing()
        assertEquals(ListingMode.NORMAL, recreated.listing())
    }

    @Test fun recreationWithStagedHeardNotSentDefersFlushUntilCleanListing() {
        val persist = FakePersist()
        val first = ProvisioningVerification(persist)
        first.provisioningEntry()
        val session = FakeSession()
        val flushed = mutableListOf<Long>()
        first.flushPendingHeard(session, listOf(heard(7L)), flushed::add)
        assertEquals("pending heard write deferred, no STORE", emptyList<Long>(), session.seen)
        assertEquals(emptyList<Long>(), flushed)
        // Recreated process, still pending: the queued flush stays deferred.
        val recreated = ProvisioningVerification(persist)
        recreated.flushPendingHeard(session, listOf(heard(7L)), flushed::add)
        assertEquals(emptyList<Long>(), session.seen)
        recreated.cleanListing()
        recreated.flushPendingHeard(session, listOf(heard(7L)), flushed::add)
        assertEquals(listOf(7L), session.seen)
        assertEquals(listOf(7L), flushed)
    }

    @Test fun ordinaryRestartPositiveControlFlushesIntendedMark() {
        val persist = FakePersist(stored = false)
        val restarted = ProvisioningVerification(persist)
        assertEquals(ListingMode.NORMAL, restarted.listing())
        val session = FakeSession()
        val flushed = mutableListOf<Long>()
        restarted.flushPendingHeard(session, listOf(heard(7L)), flushed::add)
        assertEquals("ordinary restart flushes the intended mark at once", listOf(7L), session.seen)
        assertEquals(listOf(7L), flushed)
    }

    @Test fun secondProvisioningSameProcessFirstListingReadOnlyAgain() {
        val persist = FakePersist()
        val v = ProvisioningVerification(persist)
        v.provisioningEntry()
        v.cleanListing()
        assertEquals(ListingMode.NORMAL, v.listing())
        v.provisioningEntry() // second turnOn
        v.provisioningEntry() // second Ready STATUS
        assertEquals(ListingMode.READ_ONLY, v.listing())
        v.cleanListing()
        assertEquals(ListingMode.NORMAL, v.listing())
    }

    @Test fun turnedOffAbandonsBinding() {
        val persist = FakePersist()
        val v = ProvisioningVerification(persist)
        v.provisioningEntry()
        assertEquals(ListingMode.READ_ONLY, v.listing())
        v.abandon()
        assertEquals(ListingMode.NORMAL, v.listing())
        assertFalse(persist.stored)
    }
}
