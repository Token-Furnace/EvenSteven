package org.evensteven.phone.service.npucaption

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The transcriber's pack lease (#834): taken once from bind, released
 * exactly once on every end - stop, give-up, failure - with racing
 * ends never double-releasing another call's lease.
 */
class NpuCaptionLeaseGuardTest {

    private class CountingGuard(packId: String = "nemotron-35") {
        var acquires = 0
        var releases = 0
        val guard = NpuCaptionLeaseGuard(packId, { acquires++ }, { releases++ })
    }

    @Test
    fun acquireOnce_releaseOnce_balances() {
        val h = CountingGuard()
        assertTrue(h.guard.acquireOnce())
        assertTrue(h.guard.isHeld)
        assertTrue(h.guard.releaseOnce())
        assertFalse(h.guard.isHeld)
        assertEquals(1, h.acquires)
        assertEquals(1, h.releases)
    }

    @Test
    fun doubleAcquireAndDoubleReleaseCountOnce() {
        val h = CountingGuard()
        assertTrue(h.guard.acquireOnce())
        assertFalse(h.guard.acquireOnce())
        assertTrue(h.guard.releaseOnce())
        assertFalse(h.guard.releaseOnce())
        assertEquals(1, h.acquires)
        assertEquals(1, h.releases)
    }

    @Test
    fun releaseWithoutAcquireChangesNothing() {
        val h = CountingGuard()
        assertFalse(h.guard.releaseOnce())
        assertEquals(0, h.releases)
    }

    @Test
    fun refusedAcquireTakesNoLease() {
        val h = CountingGuard()
        // The transcriber refuses to lease once stop() has begun.
        assertFalse(h.guard.acquireOnce { false })
        assertEquals(0, h.acquires)
        assertTrue(h.guard.acquireOnce())
        assertEquals(1, h.acquires)
    }

    @Test
    fun everyEndReleasesExactlyOnce() {
        // Stop path, give-up path and a stop racing a give-up all end
        // in releaseOnce(); whichever lands first does the work.
        for (endOrder in listOf(listOf("stop", "giveup"), listOf("giveup", "stop"))) {
            val h = CountingGuard()
            assertTrue(h.guard.acquireOnce())
            endOrder.forEach { h.guard.releaseOnce() }
            assertEquals(endOrder.toString(), 1, h.releases)
            assertFalse(h.guard.isHeld)
        }
    }

    @Test
    fun realLeaseBlocksRemovalUntilReleased() {
        val packId = "nemotron-35"
        val guard = NpuCaptionLeaseGuard(packId)
        try {
            assertTrue(guard.acquireOnce())
            assertTrue(NpuCaptionInUse.isInUse(packId))
            assertFalse(NpuCaptionInUse.guardedDelete(packId) { })
            assertTrue(guard.releaseOnce())
            assertFalse(NpuCaptionInUse.isInUse(packId))
            var deleted = false
            assertTrue(NpuCaptionInUse.guardedDelete(packId) { deleted = true })
            assertTrue(deleted)
        } finally {
            guard.releaseOnce()
        }
    }
}
