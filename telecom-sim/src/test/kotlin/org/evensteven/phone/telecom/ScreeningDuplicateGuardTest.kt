package org.evensteven.phone.telecom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Cross-delivery duplicate guard (#35): `screenAndRespondOnce` caps responds
 * within one `onScreenCall` invocation; this guard additionally suppresses
 * duplicate deliveries of the same call across invocations. A callback that
 * sends nothing never reaches the respond lambda, so it never consumes the
 * key — that path is covered by the core tests in ScreeningRespondOnceTest.
 */
class ScreeningDuplicateGuardTest {

    @Test
    fun firstClaimWinsDuplicateIsSuppressed() {
        val guard = ScreeningDuplicateGuard()
        assertTrue(guard.tryClaim("call-a"))
        assertFalse(guard.tryClaim("call-a"))
        assertFalse(guard.tryClaim("call-a"))
    }

    @Test
    fun simultaneousCallsEachClaimIndependently() {
        val guard = ScreeningDuplicateGuard()
        assertTrue(guard.tryClaim("call-a"))
        assertTrue(guard.tryClaim("call-b"))
        assertFalse(guard.tryClaim("call-a"))
        assertFalse(guard.tryClaim("call-b"))
    }

    @Test
    fun concurrentDuplicateClaimsSucceedExactlyOnce() {
        val guard = ScreeningDuplicateGuard()
        val threads = 16
        val successes = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        repeat(threads) {
            pool.execute {
                start.await()
                if (guard.tryClaim("call-a")) successes.incrementAndGet()
            }
        }
        start.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        assertEquals(1, successes.get())
    }

    @Test
    fun retentionIsBoundedAndEvictsTheOldestIdentity() {
        val guard = ScreeningDuplicateGuard(maxRetainedCallIds = 2)
        assertTrue(guard.tryClaim("a"))
        assertTrue(guard.tryClaim("b"))
        assertTrue(guard.tryClaim("c"))
        assertEquals("memory stays bounded", 2, guard.retainedCount())
        // Documented bound: an identity evicted many calls later is fresh again.
        assertTrue(guard.tryClaim("a"))
        assertEquals(2, guard.retainedCount())
    }

    @Test(expected = IllegalArgumentException::class)
    fun nonPositiveRetentionIsRejected() {
        ScreeningDuplicateGuard(maxRetainedCallIds = 0)
    }

    // ---------- call identity ----------

    @Test
    fun callKeyIsStableForDuplicatesAndDistinctAcrossCalls() {
        assertEquals("tel:+15551234567@5", screeningCallKey("tel:+15551234567", 5))
        assertEquals(
            "duplicate delivery repeats the key",
            screeningCallKey("tel:+15551234567", 5),
            screeningCallKey("tel:+15551234567", 5),
        )
        assertNotEquals(
            screeningCallKey("tel:+15551234567", 5),
            screeningCallKey("tel:+15551234567", 6),
        )
        assertNotEquals(
            screeningCallKey("tel:+15551234567", 5),
            screeningCallKey("tel:+15550000000", 5),
        )
    }

    @Test
    fun missingHandleStillYieldsANonBlankKey() {
        assertEquals("unknown@5", screeningCallKey(null, 5))
    }
}
