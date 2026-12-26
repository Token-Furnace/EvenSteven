package org.evensteven.phone.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** #983: tab labels follow the user's font scale only up to what fits. */
class NavLabelFontScaleTest {
    @Test
    fun smallScalesAreKeptAndLargeOnesCapped() {
        assertEquals(1.0f, navLabelFontScale(1.0f), 0f)
        assertEquals(1.15f, navLabelFontScale(2.0f), 0f)
    }
}
