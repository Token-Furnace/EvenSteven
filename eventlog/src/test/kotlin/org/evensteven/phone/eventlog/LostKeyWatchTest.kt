package org.evensteven.phone.eventlog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LostKeyWatchTest {
    private var stored = LostKeyWatch.UNKNOWN
    private var boot = 7
    private val watch = LostKeyWatch({ stored }, { stored = it }, { boot })

    @Test
    fun aGlitchThatPassesIsNeverALoss() {
        watch.missing()
        watch.missing()
        assertFalse("no restart yet", watch.isLost)
        watch.found()
        boot = 8
        watch.missing()
        assertFalse("a later glitch counts from its own start", watch.isLost)
    }

    @Test
    fun aKeyStillMissingAfterARestartIsLostUntilItIsFound() {
        watch.missing()
        boot = 8
        watch.missing()
        assertTrue(watch.isLost)
        watch.found()
        assertFalse(watch.isLost)
        assertEquals(LostKeyWatch.UNKNOWN, stored)
    }

    @Test
    fun anUnknownBootCountProvesNothing() {
        boot = LostKeyWatch.UNKNOWN
        watch.missing()
        boot = 8
        watch.missing()
        assertFalse(watch.isLost)
        boot = LostKeyWatch.UNKNOWN
        watch.missing()
        assertFalse(watch.isLost)
    }
}
