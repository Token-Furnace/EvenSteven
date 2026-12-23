package org.evensteven.phone.service.captionmodel

import org.evensteven.phone.service.CaptionModelPack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A model pack leased by a live engine must not be deletable under it (#834 review). */
class CaptionModelInUseTest {

    @Test
    fun `delete is refused while a lease is held and allowed after release`() {
        var deleted = false
        CaptionModelInUse.acquire(CaptionModelPack.NEMOTRON)
        try {
            assertTrue(CaptionModelInUse.isInUse(CaptionModelPack.NEMOTRON))
            assertFalse(CaptionModelInUse.guardedDelete(CaptionModelPack.NEMOTRON) { deleted = true })
            assertFalse(deleted)
            // The other pack is unaffected by this lease.
            assertTrue(CaptionModelInUse.guardedDelete(CaptionModelPack.MOONSHINE) { deleted = true })
            assertTrue(deleted)
        } finally {
            CaptionModelInUse.release(CaptionModelPack.NEMOTRON)
        }
        deleted = false
        assertFalse(CaptionModelInUse.isInUse(CaptionModelPack.NEMOTRON))
        assertTrue(CaptionModelInUse.guardedDelete(CaptionModelPack.NEMOTRON) { deleted = true })
        assertTrue(deleted)
    }

    @Test
    fun `leases nest and release never goes negative`() {
        CaptionModelInUse.acquire(CaptionModelPack.MOONSHINE)
        CaptionModelInUse.acquire(CaptionModelPack.MOONSHINE)
        try {
            CaptionModelInUse.release(CaptionModelPack.MOONSHINE)
            assertTrue(CaptionModelInUse.isInUse(CaptionModelPack.MOONSHINE))
        } finally {
            CaptionModelInUse.release(CaptionModelPack.MOONSHINE)
            CaptionModelInUse.release(CaptionModelPack.MOONSHINE)
        }
        assertFalse(CaptionModelInUse.isInUse(CaptionModelPack.MOONSHINE))
        assertEquals(0, countOf(CaptionModelPack.MOONSHINE))
    }

    @Test
    fun `NONE is never in use and never deletes`() {
        assertFalse(CaptionModelInUse.guardedDelete(CaptionModelPack.NONE) { error("must not run") })
    }

    private fun countOf(pack: CaptionModelPack): Int {
        var n = 0
        while (CaptionModelInUse.isInUse(pack) && n < 10) {
            CaptionModelInUse.release(pack)
            n++
        }
        return n
    }
}
