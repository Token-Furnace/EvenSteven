package org.evensteven.phone.sip.baresip

import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.PcmTapSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * #834 G1: NativeBaresipTapPort pull loop pins, with a fake native bridge
 * (no library needed).
 *
 * - frames from both native rings reach the sink tagged with the logical
 *   call key, their direction and the observed native rate;
 * - a native staging-ring overflow reaches the sink as an injected gap;
 * - stop() performs a final drain and disables the native tap exactly once;
 * - an unavailable native tap reports false and starts nothing.
 */
class NativeBaresipTapPortTest {

    private class FakeTapBridge : BaresipTapBridge {
        val enableCalls = mutableListOf<Pair<String, Boolean>>()
        var enableResult = 0
        var nearRate = 8000
        var farRate = 16000
        private val near = ArrayDeque<ShortArray>()
        private val far = ArrayDeque<ShortArray>()
        private val gaps = ArrayDeque<Pair<PcmTapDirection, Long>>()

        @Synchronized
        fun queueFrames(direction: PcmTapDirection, samples: ShortArray) {
            (if (direction == PcmTapDirection.NEAR) near else far) += samples
        }

        @Synchronized
        fun queueGap(direction: PcmTapDirection, droppedSamples: Long) {
            gaps += direction to droppedSamples
        }

        @Synchronized
        override fun enable(callId: String, enabled: Boolean): Int {
            enableCalls += callId to enabled
            return enableResult
        }

        @Synchronized
        override fun drain(
            callId: String,
            direction: PcmTapDirection,
            out: ShortArray,
            maxSamples: Int,
        ): Int {
            val queue = if (direction == PcmTapDirection.NEAR) near else far
            val frame = queue.removeFirstOrNull() ?: return 0
            val n = minOf(frame.size, maxSamples, out.size)
            frame.copyInto(out, 0, 0, n)
            return n
        }

        override fun rate(callId: String, direction: PcmTapDirection): Int =
            if (direction == PcmTapDirection.NEAR) nearRate else farRate

        override fun stats(callId: String): LongArray =
            LongArray(BaresipTapStats.TOTAL_SLOTS)

        @Synchronized
        override fun consumeGap(callId: String, direction: PcmTapDirection): Long {
            val index = gaps.indexOfFirst { it.first == direction }
            if (index < 0) return 0
            return gaps.removeAt(index).second
        }
    }

    private class RecordingSink : PcmTapSink {
        data class Frame(val callKey: String, val direction: PcmTapDirection, val rate: Int, val count: Int)
        data class Gap(val callKey: String, val direction: PcmTapDirection, val dropped: Long)

        val frames = CopyOnWriteArrayList<Frame>()
        val gaps = CopyOnWriteArrayList<Gap>()
        val frameLatch = CountDownLatch(2)
        val gapLatch = CountDownLatch(1)

        override fun tapStarted(callKey: String) = Unit
        override fun tapStopped(callKey: String) = Unit

        override fun onPcmFrames(
            callKey: String,
            direction: PcmTapDirection,
            samples: ShortArray,
            sampleRateHz: Int,
        ) {
            frames += Frame(callKey, direction, sampleRateHz, samples.size)
            frameLatch.countDown()
        }

        override fun tapGap(
            callKey: String,
            direction: PcmTapDirection,
            droppedSamples: Long,
            sampleRateHz: Int,
        ) {
            gaps += Gap(callKey, direction, droppedSamples)
            gapLatch.countDown()
        }
    }

    private fun awaitUntil(timeoutMs: Long = 2000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    @Test
    fun framesReachTheSinkWithKeyDirectionAndRate() {
        val bridge = FakeTapBridge()
        val sink = RecordingSink()
        val port = NativeBaresipTapPort(FakeBaresipPort(), { bridge })
        assertTrue(port.startPcmTap("key-1", "bc-1", sink))
        bridge.queueFrames(PcmTapDirection.NEAR, shortArrayOf(1, 2, 3, 4))
        bridge.queueFrames(PcmTapDirection.FAR, shortArrayOf(9, 8, 7, 6))
        assertTrue(sink.frameLatch.await(2, TimeUnit.SECONDS))
        val near = sink.frames.single { it.direction == PcmTapDirection.NEAR }
        assertEquals("key-1", near.callKey)
        assertEquals(8000, near.rate)
        assertEquals(4, near.count)
        val far = sink.frames.single { it.direction == PcmTapDirection.FAR }
        assertEquals("key-1", far.callKey)
        assertEquals(16000, far.rate)
        port.stopPcmTap("key-1")
    }

    @Test
    fun nativeOverflowBecomesAnInjectedGap() {
        val bridge = FakeTapBridge()
        val sink = RecordingSink()
        val port = NativeBaresipTapPort(FakeBaresipPort(), { bridge })
        assertTrue(port.startPcmTap("key-1", "bc-1", sink))
        bridge.queueGap(PcmTapDirection.FAR, 320)
        assertTrue(sink.gapLatch.await(2, TimeUnit.SECONDS))
        val gap = sink.gaps.single()
        assertEquals("key-1", gap.callKey)
        assertEquals(PcmTapDirection.FAR, gap.direction)
        assertEquals(320L, gap.dropped)
        port.stopPcmTap("key-1")
    }

    @Test
    fun stopDrainsFinallyAndDisablesTheNativeTapOnce() {
        val bridge = FakeTapBridge()
        val sink = RecordingSink()
        val port = NativeBaresipTapPort(FakeBaresipPort(), { bridge })
        assertTrue(port.startPcmTap("key-1", "bc-1", sink))
        // Stage a frame right before the stop: the final drain must deliver it.
        bridge.queueFrames(PcmTapDirection.NEAR, shortArrayOf(5, 5, 5))
        port.stopPcmTap("key-1")
        assertTrue(sink.frames.any { it.direction == PcmTapDirection.NEAR && it.count == 3 })
        assertEquals(
            listOf("bc-1" to true, "bc-1" to false),
            bridge.enableCalls,
        )
        assertEquals(0, port.activeDrainers())
        // A second stop is a no-op (no second disable).
        port.stopPcmTap("key-1")
        assertEquals(2, bridge.enableCalls.size)
    }

    @Test
    fun unavailableNativeTapStartsNothing() {
        val bridge = FakeTapBridge().apply { enableResult = -1 }
        val port = NativeBaresipTapPort(FakeBaresipPort(), { bridge })
        assertFalse(port.startPcmTap("key-1", "bc-1", RecordingSink()))
        assertEquals(0, port.activeDrainers())
        port.stopPcmTap("key-1")
        assertEquals(listOf("bc-1" to true), bridge.enableCalls)
    }

    @Test
    fun duplicateStartKeepsOneDrainer() {
        val bridge = FakeTapBridge()
        val port = NativeBaresipTapPort(FakeBaresipPort(), { bridge })
        assertTrue(port.startPcmTap("key-1", "bc-1", RecordingSink()))
        assertTrue(port.startPcmTap("key-1", "bc-1", RecordingSink()))
        assertEquals(1, port.activeDrainers())
        assertEquals(1, bridge.enableCalls.count { it.second })
        port.stopPcmTap("key-1")
    }
}
