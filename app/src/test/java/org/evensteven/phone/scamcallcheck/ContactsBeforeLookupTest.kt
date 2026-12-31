package org.evensteven.phone.scamcallcheck

import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckCaller
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckEngine
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckNumbers
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckSkip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactsBeforeLookupTest {
    private fun check(limitMs: Long, resolve: () -> CallerIdentity) =
        ScamCallCheckLookups.contactsBeforeLookup("test", limitMs, resolve)

    @Test fun slowContactsAfterAColdStartStillAnswer() {
        // Longer than the 500 ms of call screening, which lost this lookup.
        assertEquals(CallerIdentity.Unsaved, check(ScamCallCheckLookups.CONTACTS_BEFORE_SEND_MS) { Thread.sleep(800); CallerIdentity.Unsaved })
    }

    @Test fun contactsThatDoNotAnswerOrFailSendNothing() {
        listOf(check(50) { Thread.sleep(5_000); CallerIdentity.Unsaved }, check(5_000) { error("provider died") }).forEach {
            assertEquals(CallerIdentity.LookupError, it)
            assertEquals(ScamCallCheckSkip.UNVERIFIED_CONTACT, ScamCallCheckNumbers.skip(ScamCallCheckCaller(number = "+18665550147", identity = it, homeCountry = "US")))
        }
    }

    @Test fun theLastCheckLeavesTimeForTheAnswer() {
        assertTrue(ScamCallCheckLookups.CONTACTS_BEFORE_SEND_MS <= ScamCallCheckEngine.DEFAULT_TIMEOUT_MS - 1_000)
    }
}
