package org.evensteven.phone.service.moonshine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DESIGN-B 6.1: bounded per-leg chunk queue - drop-oldest overflow, exact
 * per-chunk counters, backlog bound capacity + one chunk.
 */
class ChunkQueueTest {

    private fun pcm(value: Int) = ShortArray(1280) { value.toShort() }

    @Test
    fun dropsOldestOnOverflow() {
        val queue = ChunkQueue(capacityChunks = 3)
        queue.offer(pcm(1), 100, 1)
        queue.offer(pcm(2), 200, 1)
        queue.offer(pcm(3), 300, 1)
        assertEquals(3, queue.size())
        queue.offer(pcm(4), 400, 1)
        assertEquals("backlog stays at capacity", 3, queue.size())
        assertEquals("one evicted chunk", 1, queue.overflowEventCount().toInt())
        assertEquals("evicted samples counted", 1280, queue.droppedSampleCount().toInt())
        // The OLDEST (value 1) went, not the newest.
        assertEquals(200L, queue.poll()?.capturedAtMs)
        assertEquals(300L, queue.poll()?.capturedAtMs)
        assertEquals(400L, queue.poll()?.capturedAtMs)
    }

    @Test
    fun countersArePerEvictedChunk() {
        val queue = ChunkQueue(capacityChunks = 2)
        repeat(5) { queue.offer(pcm(it), it.toLong(), 1) }
        assertEquals(3, queue.overflowEventCount().toInt())
        assertEquals(3 * 1280, queue.droppedSampleCount().toInt())
    }

    @Test
    fun clearDiscardsBacklog() {
        val queue = ChunkQueue(capacityChunks = 4)
        repeat(4) { queue.offer(pcm(it), it.toLong(), 1) }
        queue.clear()
        assertEquals(0, queue.size())
        assertEquals(0.0, queue.occupancy(), 0.0)
        assertEquals(null, queue.poll())
    }

    @Test
    fun occupancyTracksSize() {
        val queue = ChunkQueue(capacityChunks = 4)
        queue.offer(pcm(0), 0, 1)
        assertEquals(0.25, queue.occupancy(), 1e-9)
        queue.offer(pcm(1), 1, 1)
        assertEquals(0.5, queue.occupancy(), 1e-9)
    }

    @Test
    fun generationRidesWithChunk() {
        val queue = ChunkQueue(capacityChunks = 4)
        queue.offer(pcm(0), 0, generation = 9)
        assertEquals(9L, queue.poll()?.generation)
    }

    @Test
    fun producerEvictionStaysBounded() {
        val queue = ChunkQueue(capacityChunks = 16)
        repeat(10_000) { queue.offer(pcm(0), it.toLong(), 1) }
        assertTrue("never more than capacity", queue.size() <= 16)
    }
}
