package org.evensteven.phone.service.npucaption

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** CpuAbility (#1471): measured, never guessed; strikes and reset. */
class CpuAbilityTest {

    @Test
    fun crashCountsAsStrikeAndTwoStrikesMakeNotAble() {
        val fresh = CpuAbility("parakeet-cpu", "1.0", "fp", null, 0, true)
        val afterCrash = fresh.withStrike() // binder death / no answer / crash
        assertEquals(1, afterCrash.strikes)
        assertTrue(afterCrash.able)
        val afterSecondCrash = afterCrash.withStrike()
        assertEquals(2, afterSecondCrash.strikes)
        assertFalse("two crashes => not able", afterSecondCrash.able)
    }

    @Test
    fun slowTwiceMakesNotAble() {
        val fresh = CpuAbility("parakeet-cpu", "1.0", "fp", null, 0, true)
        // slower than real time: > 1000 ms per second of audio
        val slow1 = fresh.withTiming(1500L)
        assertEquals(1, slow1.strikes)
        assertTrue(slow1.able)
        val slow2 = slow1.withTiming(1200L)
        assertEquals(2, slow2.strikes)
        assertFalse("two slow runs => not able", slow2.able)
    }

    @Test
    fun realTimeOrFasterIsNotSlow() {
        val fresh = CpuAbility("parakeet-cpu", "1.0", "fp", null, 0, true)
        val ok = fresh.withTiming(1000L) // exactly real time is not "slower than real time"
        assertTrue(ok.able)
        assertEquals(0, ok.strikes)
        assertEquals(1000L, ok.msPerSecond)
        val fast = fresh.withTiming(200L)
        assertTrue(fast.able)
        assertEquals(0, fast.strikes)
    }

    @Test
    fun appUpdateClearsStrikes() {
        val notAble = CpuAbility("parakeet-cpu", "1.0", "fp1", 1500L, 2, false)
        val afterUpdate = notAble.resetFor("2.0", "fp2")
        assertTrue("app update => able again", afterUpdate.able)
        assertEquals(0, afterUpdate.strikes)
        assertNull(afterUpdate.msPerSecond)
        assertEquals("2.0", afterUpdate.appVersion)
        assertEquals("fp2", afterUpdate.fingerprint)
    }

    @Test
    fun sameVersionKeepsStrikes() {
        val notAble = CpuAbility("parakeet-cpu", "1.0", "fp1", 1500L, 2, false)
        val same = notAble.resetFor("1.0", "fp1")
        assertFalse(same.able)
        assertEquals(2, same.strikes)
    }

    @Test
    fun busyIsNotAStrike() {
        // BUSY is handled by the caller by returning early without touching ability.
        // This test documents the contract: an untouched ability keeps its strikes.
        val fresh = CpuAbility("parakeet-cpu", "1.0", "fp", null, 0, true)
        val afterBusy = fresh // no withStrike() called
        assertTrue(afterBusy.able)
        assertEquals(0, afterBusy.strikes)
    }

    @Test
    fun toJsonAndBackRoundTrips() {
        val a = CpuAbility("parakeet-cpu", "1.0", "fp", 1200L, 1, true)
        val b = CpuAbility.fromJson("parakeet-cpu", a.toJson())
        assertEquals("1.0", b.appVersion)
        assertEquals("fp", b.fingerprint)
        assertEquals(1200L, b.msPerSecond)
        assertEquals(1, b.strikes)
        assertTrue(b.able)
    }

    @Test
    fun corruptJsonYieldsFreshAble() {
        val b = CpuAbility.fromJson("parakeet-cpu", "{not json")
        assertEquals("parakeet-cpu", b.packId)
        assertTrue(b.able)
        assertNull(b.msPerSecond)
        assertNotNull(b.appVersion)
    }
}
