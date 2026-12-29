package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Test

class BluetoothLinkWaitOutcomeTest {
    private var clock = 0L
    private val timers = mutableListOf<Runnable>()
    private val applied = mutableListOf<String>()
    private var rechecksUsed = 0
    private var wait: BluetoothLinkWait? = null

    private fun startWait() {
        wait = BluetoothLinkWait({ clock }, { timers += it }, { timers -= it }).also { current ->
            current.start("call") { end, _ ->
                val decision = BluetoothAudioRoutePolicy.linkWaitOutcome(
                    end, linkConfirmed = end == BluetoothLinkWait.End.LINK_UP, rechecksUsed = rechecksUsed
                )
                when (decision) {
                    BluetoothAudioRoutePolicy.LinkWaitOutcome.APPLY_NOW -> applied += "apply"
                    BluetoothAudioRoutePolicy.LinkWaitOutcome.RECHECK_ONCE -> {
                        rechecksUsed++
                        startWait()
                    }
                    BluetoothAudioRoutePolicy.LinkWaitOutcome.APPLY_AFTER_RECHECK -> applied += "apply"
                }
            }
        }
    }

    private fun timeout() {
        clock += if (rechecksUsed == 0) BluetoothAudioRoutePolicy.BLUETOOTH_LINK_TIMEOUT_MS
            else BluetoothAudioRoutePolicy.BLUETOOTH_LINK_RECHECK_MS
        timers.single().run()
    }

    @Test
    fun linkUpAppliesAtOnceAndEndsWaitOnce() {
        startWait()
        clock = 330
        wait!!.finish(BluetoothLinkWait.End.LINK_UP)
        wait!!.finish(BluetoothLinkWait.End.LINK_UP)
        assertEquals(listOf("apply"), applied)
        assertEquals(0, timers.size)
    }

    @Test
    fun firstUnconfirmedTimeoutRechecksWithoutApplying() {
        startWait()
        timeout()
        assertEquals(emptyList<String>(), applied)
        assertEquals(1, timers.size)
        assertEquals(1, rechecksUsed)
    }

    @Test
    fun secondUnconfirmedTimeoutAppliesExactlyOnceAndEndsBoundedly() {
        startWait()
        timeout()
        timeout()
        assertEquals(listOf("apply"), applied)
        assertEquals(0, timers.size)
        assertEquals(BluetoothAudioRoutePolicy.BLUETOOTH_LINK_TIMEOUT_MS +
            BluetoothAudioRoutePolicy.BLUETOOTH_LINK_RECHECK_MS, clock)
    }

    @Test
    fun linkUpDuringRecheckAppliesAtOnce() {
        startWait()
        timeout()
        clock += 100
        wait!!.finish(BluetoothLinkWait.End.LINK_UP)
        assertEquals(listOf("apply"), applied)
        assertEquals(0, timers.size)
    }

    @Test
    fun anotherCallAppliesAtOnce() {
        val decision = BluetoothAudioRoutePolicy.linkWaitOutcome(
            BluetoothLinkWait.End.OTHER_CALL, linkConfirmed = false, rechecksUsed = 0
        )
        assertEquals(BluetoothAudioRoutePolicy.LinkWaitOutcome.APPLY_NOW, decision)
    }
}
