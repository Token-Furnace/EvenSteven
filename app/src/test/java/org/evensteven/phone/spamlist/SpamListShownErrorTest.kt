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
            if (error == SpamListError.SAVE_FAILED) assertEquals(error, shownError(lost)) else assertNull(shownError(lost))
            assertEquals(error, shownError(list.copy(hasCopy = true, error = error)))
        }
    }
}
