package org.evensteven.phone.push

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PushBindStateTest {

    @After
    fun tearDown() {
        PushBindState.clear()
    }

    @Test
    fun startsNeverBound() {
        assertEquals(0L, PushBindState.lastBindMs())
        assertEquals(0, PushBindState.bindCount())
        assertNull(PushBindState.lastBindAgeMs(System.currentTimeMillis()))
    }

    @Test
    fun onBoundRecordsTimeAndIncrementsCount() {
        val now = System.currentTimeMillis()
        PushBindState.onBound(now)
        assertEquals(now, PushBindState.lastBindMs())
        assertEquals(1, PushBindState.bindCount())
    }

    @Test
    fun lastBindAgeMsReturnsCorrectAge() {
        val now = System.currentTimeMillis()
        PushBindState.onBound(now - 100)
        val age = PushBindState.lastBindAgeMs(now)
        assertEquals(100L, age)
    }

    @Test
    fun lastBindAgeMsClampsNegativeToZero() {
        val future = System.currentTimeMillis() + 1000L
        PushBindState.onBound(future)
        val age = PushBindState.lastBindAgeMs(System.currentTimeMillis())
        assertEquals(0L, age)
    }

    @Test
    fun clearResetsAllState() {
        val now = System.currentTimeMillis()
        PushBindState.onBound(now)
        assertEquals(1, PushBindState.bindCount())

        PushBindState.clear()
        assertEquals(0L, PushBindState.lastBindMs())
        assertEquals(0, PushBindState.bindCount())
        assertNull(PushBindState.lastBindAgeMs(System.currentTimeMillis()))
    }

    @Test
    fun concurrentIncrements() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            val now = System.currentTimeMillis()
            repeat(1_000) {
                pool.submit { PushBindState.onBound(now) }
            }
            pool.shutdown()
            pool.awaitTermination(10, TimeUnit.SECONDS)
            assertEquals(1000, PushBindState.bindCount())
        } finally {
            pool.shutdownNow()
        }
    }
}
