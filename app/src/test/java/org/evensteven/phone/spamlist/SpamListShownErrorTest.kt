package org.evensteven.phone.spamlist

import org.evensteven.phone.ui.settings.shownError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A list with no local copy never claims that an earlier copy is still used. */
class SpamListShownErrorTest {
    private val list = SubscribedSpamList("id", SpamListCatalog.offers.first(), termsAcceptedMs = 1)

    @Test fun withoutACopyOnlyAFailedSaveIsShown() {
        for (error in SpamListError.entries) {
            val lost = list.copy(hasCopy = false, error = error)
            // A held list (NEEDS_REVIEW) has no copy by construction and
            // must still show its actionable remove-and-re-add message.
            val shownWithoutCopy = error == SpamListError.SAVE_FAILED || error == SpamListError.NEEDS_REVIEW
            if (shownWithoutCopy) assertEquals(error, shownError(lost)) else assertNull(shownError(lost))
            assertEquals(error, shownError(list.copy(hasCopy = true, error = error)))
        }
    }
}
