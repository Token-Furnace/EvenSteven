package org.evensteven.phone.sip

import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.sip.BluetoothHeadsetNoticePolicy.Notice
import org.evensteven.phone.sip.BluetoothHeadsetNoticePolicy.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothHeadsetNoticePolicyTest {
    private var state = State()
    private var now = 0L
    private var retries = 0
    private val seen = mutableListOf<Notice>()

    /** Ticks every 500 ms for [ms]; returns the last notice. */
    private fun run(
        ms: Long, up: Boolean?, route: AudioRoute = AudioRoute.BLUETOOTH, active: Boolean = true,
        headset: Boolean = route == AudioRoute.BLUETOOTH
    ): Notice {
        var last = Notice.NONE
        repeat((ms / 500).toInt()) {
            val (result, next) = BluetoothHeadsetNoticePolicy.tick(now, state, up, route, active, headset)
            state = next
            if (result.retry) retries++
            last = result.notice
            seen += last
            now += 500
        }
        return last
    }

    @Test fun linkInTimeSaysNothing() {
        run(1_500, false)
        assertEquals(Notice.NONE, run(5_000, true))
        assertEquals(setOf(Notice.NONE), seen.toSet())
    }

    @Test fun lateLinkSaysConnectingThenClears() {
        assertEquals(Notice.CONNECTING, run(4_500, false))
        assertEquals(Notice.NONE, run(500, true))
    }

    @Test fun neverUpEndsNotConnectedAndStaysThere() {
        run(9_000, false)
        assertEquals(Notice.NOT_CONNECTED, run(20_000, false))
        assertEquals(seen.indexOf(Notice.NOT_CONNECTED), seen.lastIndexOf(Notice.CONNECTING) + 1)
        assertEquals(1, retries)
    }

    @Test fun dropIsLostAlthoughTelecomMovedToEarpiece() {
        run(2_000, true)
        assertEquals(Notice.LOST, run(2_000, false, route = AudioRoute.EARPIECE))
        assertEquals(0, retries)
    }

    @Test fun wiredHeadsetOrSpeakerChosenOutsideTheAppEndsIt() {
        for (route in listOf(AudioRoute.WIRED_HEADSET, AudioRoute.SPEAKER)) {
            state = State()
            run(2_000, true)
            assertEquals(Notice.NONE, run(20_000, false, route = route))
        }
        assertEquals(0, retries)
    }

    @Test fun shortBlipSaysNothing() {
        run(2_000, true)
        assertEquals(Notice.NONE, run(1_000, false))
    }

    @Test fun userPickingThePhoneEndsItEvenIfRouteStillSaysBluetooth() {
        run(2_000, false)
        state = BluetoothHeadsetNoticePolicy.userPicked(state, bluetooth = false)
        assertEquals(Notice.NONE, run(20_000, false))
        assertEquals(0, retries)
    }

    @Test fun bluetoothSentThenPhoneBeforeFirstCheckStillNotices() {
        state = BluetoothHeadsetNoticePolicy.markBluetoothRequested(state)
        assertEquals(Notice.NOT_CONNECTED, run(5_500, false, route = AudioRoute.EARPIECE, headset = true))
        assertTrue(seen.contains(Notice.CONNECTING))
        assertEquals(1, retries)
    }

    @Test fun headsetListThatLoadsLateStillNotices() {
        state = BluetoothHeadsetNoticePolicy.markBluetoothRequested(state)
        run(500, false, route = AudioRoute.EARPIECE, headset = false)
        assertEquals(Notice.NOT_CONNECTED, run(5_500, false, route = AudioRoute.EARPIECE, headset = true))
        assertEquals(1, retries)
    }

    @Test fun onlyAWatchConnectedSaysNothingAndNeverRetries() {
        state = BluetoothHeadsetNoticePolicy.markBluetoothRequested(state)
        run(20_000, false, route = AudioRoute.EARPIECE, headset = false)
        assertTrue(seen.all { it == Notice.NONE })
        assertEquals(0, retries)
    }

    @Test fun aWatchOnBluetoothBeforeTheAnswerSaysNothingLaterOnThePhone() {
        run(500, null, active = false, headset = false)
        state = BluetoothHeadsetNoticePolicy.markBluetoothRequested(state)
        run(20_000, false, route = AudioRoute.EARPIECE, headset = false)
        assertTrue(seen.all { it == Notice.NONE })
        assertEquals(0, retries)
    }

    @Test fun aWatchThatStaysOnBluetoothSaysNothing() {
        state = BluetoothHeadsetNoticePolicy.markBluetoothRequested(state)
        run(20_000, false, headset = false)
        assertTrue(seen.all { it == Notice.NONE })
        assertEquals(0, retries)
    }

    @Test fun aHeadsetThatLoadsLateOnTheBluetoothRouteStillNotices() {
        run(1_000, null, active = false, headset = false)
        assertEquals(Notice.NOT_CONNECTED, run(5_500, false, headset = true))
        assertEquals(1, retries)
    }

    @Test fun lateBluetoothReportAfterPickingThePhoneSaysNothingAndNeverRetries() {
        state = BluetoothHeadsetNoticePolicy.userPicked(state, bluetooth = false)
        state = BluetoothHeadsetNoticePolicy.markBluetoothRequested(state)
        run(20_000, false, route = AudioRoute.EARPIECE, headset = true)
        assertTrue(seen.all { it == Notice.NONE })
        assertEquals(0, retries)
    }

    @Test fun neverSentToBluetoothSaysNothingEvenWithARouteOrProfile() {
        state = State()
        run(20_000, false, route = AudioRoute.EARPIECE, headset = true)
        assertEquals(Notice.NONE, seen.lastOrNull() ?: Notice.NONE)
        assertEquals(0, retries)
    }

    @Test fun pickingThePhoneClearsTheBluetoothSentMemory() {
        state = BluetoothHeadsetNoticePolicy.markBluetoothRequested(state)
        state = BluetoothHeadsetNoticePolicy.userPicked(state, bluetooth = false)
        run(20_000, false, route = AudioRoute.EARPIECE, headset = true)
        assertEquals(Notice.NONE, seen.lastOrNull() ?: Notice.NONE)
        assertEquals(0, retries)
    }

    @Test fun tryHeadsetStartsTheWaitAgainWithoutASecondRetry() {
        run(20_000, false)
        state = BluetoothHeadsetNoticePolicy.userPicked(state, bluetooth = true)
        assertEquals(Notice.NONE, run(1_500, false))
        assertEquals(Notice.NOT_CONNECTED, run(20_000, false))
        assertEquals(1, retries)
    }

    @Test fun holdIsQuietAndKeepsOneRetry() {
        run(6_000, false)
        assertEquals(Notice.NONE, run(2_000, false, active = false))
        run(20_000, false)
        assertEquals(1, retries)
    }

    @Test fun unknownLinkAndNoHeadsetSayNothing() {
        assertEquals(Notice.NONE, run(20_000, null))
        state = State()
        assertEquals(Notice.NONE, run(20_000, false, route = AudioRoute.EARPIECE))
        assertEquals(0, retries)
    }

    @Test fun failureShowsAtFiveSecondsNotEightOneRetryAtFour() {
        run(4_500, false)
        assertEquals(1, retries) // single retry at the 4 s tick, not later
        assertEquals(Notice.CONNECTING, run(500, false))
        assertEquals(Notice.NOT_CONNECTED, run(500, false)) // failure at ~5 s, not 8
        val idx = seen.indexOf(Notice.NOT_CONNECTED)
        assertFalse(seen.subList(0, idx).contains(Notice.NOT_CONNECTED))
        assertTrue(seen.subList(0, idx).contains(Notice.CONNECTING))
        assertEquals(Notice.NOT_CONNECTED, run(3_000, false))
        assertEquals(1, retries) // no second retry after the failure
    }
}
