package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1564: a call answered right after Home was pressed never sent a sound packet. */
class SilentMicWatchTest {

    private val watch = SilentMicWatch()

    private fun reopens(seconds: Int, sent: Long? = 0, micAllowed: Boolean = true): Int =
        (1..seconds).count { watch.onTick(sent, micAllowed) }

    @Test
    fun `the microphone is opened again one second after the call screen appears`() {
        assertEquals("Android would refuse it off screen", 0, reopens(5, micAllowed = false))
        assertTrue(watch.onTick(0, micAllowed = true))
    }

    @Test
    fun `a call that is on screen but silent from the start is repaired after two seconds`() {
        assertFalse(watch.onTick(0, micAllowed = true))
        assertTrue(watch.onTick(0, micAllowed = true))
    }

    @Test
    fun `a call that sends sound is left alone`() {
        assertEquals(0, (1..60L).count { watch.onTick(it * 50, micAllowed = true) })
    }

    @Test
    fun `sound after the repair ends it`() {
        assertEquals(1, reopens(2))
        assertEquals(0, (1..60L).count { watch.onTick(it * 50, micAllowed = true) })
    }

    @Test
    fun `a call that stays silent is interrupted three times at most`() {
        assertEquals(SilentMicWatch.MAX_ATTEMPTS, reopens(300))
    }

    @Test
    fun `a second attempt waits until the first had time to work`() {
        assertEquals(1, reopens(2))
        assertEquals(0, reopens(SilentMicWatch.SETTLE_TICKS + SilentMicWatch.SILENT_TICKS - 1))
        assertEquals(1, reopens(1))
    }

    @Test
    fun `muted or held seconds do not count as silence`() {
        repeat(30) {
            assertFalse(watch.onTick(0, micAllowed = true))
            watch.pause(0)
        }
    }

    @Test
    fun `a microphone lost in the middle of a call is noticed`() {
        assertFalse(watch.onTick(500, micAllowed = true))
        assertEquals(1, reopens(2, sent = 500))
    }

    @Test
    fun `a count that starts again at zero is not silence yet`() {
        assertFalse(watch.onTick(500, micAllowed = true))
        assertFalse(watch.onTick(0, micAllowed = true))
        assertFalse(watch.onTick(0, micAllowed = true))
        assertTrue(watch.onTick(0, micAllowed = true))
    }

    @Test
    fun `an engine without a packet count never triggers it`() {
        assertEquals(0, reopens(30, sent = null))
    }
}
