package org.evensteven.phone.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IncomingCallUiVisibilityTest {
    @Test
    fun headsUpOnlyForIncomingWithoutCallScreen() {
        assertTrue(useHeadsUpCallChannel(isIncoming = true, callScreenVisible = false))
        assertFalse(useHeadsUpCallChannel(isIncoming = true, callScreenVisible = true))
        assertFalse(useHeadsUpCallChannel(isIncoming = false, callScreenVisible = false))
    }
}
