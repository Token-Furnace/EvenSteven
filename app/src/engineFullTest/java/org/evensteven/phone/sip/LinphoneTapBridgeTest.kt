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
        // Models the native ring: pre-gap frames are served until the boundary,
        // then only the gap is reported, then post-gap frames.
        val preFrames = mutableMapOf<Pair<Int, Int>, ArrayDeque<ShortArray>>()
        val postFrames = mutableMapOf<Pair<Int, Int>, ArrayDeque<ShortArray>>()
        val drops = mutableMapOf<Pair<Int, Int>, Long>()
        val rates = mutableMapOf<Int, Int>()

        override fun register(corePtr: Long): Boolean = true
        override fun setEchoCancellerName(name: String) {
            names.addLast(name)
            currentName = name
        }

        override fun echoCancellerName(): String? = currentName
        val slots = mutableMapOf<String, Int>()
        var bindCalls = 0

        override fun bind(callPtr: Long, callKey: String): Int {
            bindCalls++
            return slots.getOrPut(callKey) { nextSlot++ }
        }

        override fun unbind(callKey: String) {
            unbindCalls.add(callKey)
            slots.remove(callKey)
        }

        override fun drain(slot: Int, generation: Int, direction: Int, out: ShortArray): Int {
            val key = slot to direction
            val pre = preFrames[key]
            val frame = when {
                pre != null && pre.isNotEmpty() -> pre.removeFirst()
                (drops[key] ?: 0L) > 0L -> return 0 // gap boundary reached
                else -> postFrames[key]?.removeFirstOrNull() ?: return 0
            }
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
        val events = mutableListOf<String>()

        override fun tapStarted(callKey: String) = Unit
        override fun onPcmFrames(
            callKey: String,
            direction: PcmTapDirection,
            samples: ShortArray,
            sampleRateHz: Int,
        ) {
            frames.add(Frame(callKey, direction, samples.toList(), sampleRateHz))
            events.add("F:${samples.joinToString(",")}")
        }

        override fun tapStopped(callKey: String) = Unit
        override fun tapDropped(
            callKey: String,
            direction: PcmTapDirection,
            droppedSamples: Long,
            sampleRateHz: Int,
        ) {
            drops.add(Triple(callKey, direction, droppedSamples))
            events.add("D:$droppedSamples")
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
        // K6: a second bind ALWAYS goes to the native side - the SDK recreates
        // the EC filter instance on stream recreation and the native bind is
        // idempotent for the same live filter. Never skip on a cached callKey.
        assertEquals(0, bridge.bind(callPtr = 42L, callKey = "callA"))
        assertEquals(2, native.bindCalls)

        native.postFrames[0 to 0] = ArrayDeque(listOf(shortArrayOf(1, 2, 3)))
        native.postFrames[0 to 1] = ArrayDeque(listOf(shortArrayOf(4, 5)))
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
    fun preGapBacklogIsDeliveredBeforeTheGapAndPostGapAfterIt() {
        val native = FakeTapNative()
        val bridge = LinphoneTapBridge(native, autoStartDrain = false)
        val sink = RecordingSink()
        bridge.attachSink("callA", sink)
        bridge.bind(1L, "callA")
        native.preFrames[0 to 0] = ArrayDeque(
            listOf(shortArrayOf(10), shortArrayOf(11)),
        )
        native.drops[0 to 0] = 200L
        native.postFrames[0 to 0] = ArrayDeque(listOf(shortArrayOf(12)))

        bridge.drainOnce(ShortArray(16))

        // K2: never [A, GAP, B] - the surviving pre-gap backlog precedes the gap.
        assertEquals(listOf("F:10", "F:11", "D:200", "F:12"), sink.events)
    }

    @Test
    fun unbindDeliversTheStagedTailAndGapBeforeReleasingTheSlot() {
        val native = FakeTapNative()
        val bridge = LinphoneTapBridge(native, autoStartDrain = false)
        val sink = RecordingSink()
        bridge.attachSink("callA", sink)
        bridge.bind(1L, "callA")
        native.preFrames[0 to 0] = ArrayDeque(listOf(shortArrayOf(7, 8)))
        native.drops[0 to 0] = 100L

        bridge.unbind("callA")

        // K10: no tail loss and no silently dropped staged overflow.
        assertEquals(listOf("F:7,8", "D:100"), sink.events)
        assertEquals(listOf("callA"), native.unbindCalls)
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
