package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #834: pure-JVM tests of the Linphone tap bridge routing. The native surface is
 * faked, so this runs without the tap library or a device.
 */
class LinphoneTapBridgeTest {

    private class FakeTapNative : LinphoneTapBridge.TapNative {
        val names = ArrayDeque<String?>()
        var currentName: String? = "MSWebRTCAEC"
        var nextSlot = 0
        var unbindCalls = mutableListOf<String>()
        var resetCalls = 0
        var forceCalls = mutableListOf<Long>()
        var forceResult = 1
        val frames = mutableMapOf<Pair<Int, Int>, ArrayDeque<ShortArray>>()
        val drops = mutableMapOf<Pair<Int, Int>, Long>()
        val rates = mutableMapOf<Int, Int>()

        override fun register(corePtr: Long): Boolean = true
        override fun setEchoCancellerName(name: String) {
            names.addLast(name)
            currentName = name
        }

        override fun echoCancellerName(): String? = currentName
        override fun bind(callPtr: Long, callKey: String): Int = nextSlot++
        override fun unbind(callKey: String) {
            unbindCalls.add(callKey)
        }

        override fun drain(slot: Int, generation: Int, direction: Int, out: ShortArray): Int {
            val frames = frames[slot to direction] ?: return 0
            val frame = frames.removeFirstOrNull() ?: return 0
            frame.copyInto(out, 0)
            return frame.size
        }

        override fun takeDropped(slot: Int, generation: Int, direction: Int): Long =
            drops.remove(slot to direction) ?: 0L

        override fun rate(slot: Int, generation: Int): Int = rates[slot] ?: 16000
        override fun generation(slot: Int): Int = slot + 100
        override fun setPaused(slot: Int, generation: Int, paused: Boolean) = Unit
        override fun setNearMuted(slot: Int, generation: Int, muted: Boolean) = Unit
        override fun stats(slot: Int, out: LongArray) = Unit
        override fun forceSoftwareEc(callPtr: Long): Int {
            forceCalls.add(callPtr)
            return forceResult
        }

        override fun reset() {
            resetCalls++
        }
    }

    private class RecordingSink : PcmTapSink {
        data class Frame(val callKey: String, val direction: PcmTapDirection, val samples: List<Short>, val rate: Int)

        val frames = mutableListOf<Frame>()
        val drops = mutableListOf<Triple<String, PcmTapDirection, Long>>()

        override fun tapStarted(callKey: String) = Unit
        override fun onPcmFrames(
            callKey: String,
            direction: PcmTapDirection,
            samples: ShortArray,
            sampleRateHz: Int,
        ) {
            frames.add(Frame(callKey, direction, samples.toList(), sampleRateHz))
        }

        override fun tapStopped(callKey: String) = Unit
        override fun tapDropped(
            callKey: String,
            direction: PcmTapDirection,
            droppedSamples: Long,
            sampleRateHz: Int,
        ) {
            drops.add(Triple(callKey, direction, droppedSamples))
        }
    }

    @Test
    fun bindIsIdempotentAndRoutesFramesByDirection() {
        val native = FakeTapNative()
        val bridge = LinphoneTapBridge(native, autoStartDrain = false)
        val sink = RecordingSink()
        bridge.attachSink("callA", sink)

        val slot = bridge.bind(callPtr = 42L, callKey = "callA")
        assertEquals(0, slot)
        // Second bind for the same call returns the same slot, no native call.
        assertEquals(0, bridge.bind(callPtr = 42L, callKey = "callA"))

        native.frames[0 to 0] = ArrayDeque(listOf(shortArrayOf(1, 2, 3)))
        native.frames[0 to 1] = ArrayDeque(listOf(shortArrayOf(4, 5)))
        val delivered = bridge.drainOnce(ShortArray(16))

        assertEquals(2, delivered)
        assertEquals(2, sink.frames.size)
        assertEquals(PcmTapDirection.NEAR, sink.frames[0].direction)
        assertEquals(listOf<Short>(1, 2, 3), sink.frames[0].samples)
        assertEquals(16000, sink.frames[0].rate)
        assertEquals("callA", sink.frames[0].callKey)
        assertEquals(PcmTapDirection.FAR, sink.frames[1].direction)
        assertEquals(listOf<Short>(4, 5), sink.frames[1].samples)

        bridge.unbind("callA")
        assertEquals(listOf("callA"), native.unbindCalls)
        assertFalse(bridge.isBound("callA"))
    }

    @Test
    fun nativeDropsSurfaceAsTapDropped() {
        val native = FakeTapNative()
        val bridge = LinphoneTapBridge(native, autoStartDrain = false)
        val sink = RecordingSink()
        bridge.attachSink("callA", sink)
        bridge.bind(1L, "callA")
        native.drops[0 to 0] = 480L

        bridge.drainOnce(ShortArray(16))

        assertEquals(1, sink.drops.size)
        assertEquals(Triple("callA", PcmTapDirection.NEAR, 480L), sink.drops[0])
    }

    @Test
    fun enableCapturesPreviousNameAndDisableRestoresStockNeverNull() {
        val native = FakeTapNative()
        val bridge = LinphoneTapBridge(native, autoStartDrain = false)

        bridge.enable()
        assertEquals("EvenStevenTap", native.currentName)

        bridge.disable()
        assertEquals("MSWebRTCAEC", native.currentName)
        assertEquals(1, native.resetCalls)

        // A factory whose name was unset restores the non-null stock default.
        native.currentName = null
        bridge.enable()
        bridge.disable()
        assertEquals("MSWebRTCAEC", native.currentName)
    }

    @Test
    fun forceSoftwareEcIsForwardedAndStatsRequireABinding() {
        val native = FakeTapNative()
        val bridge = LinphoneTapBridge(native, autoStartDrain = false)
        assertNull(bridge.stats("callA"))
        bridge.bind(7L, "callA")
        assertEquals(1, bridge.forceSoftwareEc(7L))
        assertEquals(listOf(7L), native.forceCalls)
        assertTrue(bridge.isBound("callA"))
    }
}
