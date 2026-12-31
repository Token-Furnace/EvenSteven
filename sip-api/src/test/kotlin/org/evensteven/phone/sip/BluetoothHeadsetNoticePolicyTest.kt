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
            val (result, next) = BluetoothHeadsetNoticePolicy.tick(
                now, state, up, route, active, headset, HeadsetStatusRecorder.snapshot()
            )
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
        state = BluetoothHeadsetNoticePolicy.userPicked(state, bluetooth = false, nowMs = now)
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
        state = BluetoothHeadsetNoticePolicy.userPicked(state, bluetooth = false, nowMs = now)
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
        state = BluetoothHeadsetNoticePolicy.userPicked(state, bluetooth = false, nowMs = now)
        run(20_000, false, route = AudioRoute.EARPIECE, headset = true)
        assertEquals(Notice.NONE, seen.lastOrNull() ?: Notice.NONE)
        assertEquals(0, retries)
    }

    @Test fun tryHeadsetStartsTheWaitAgainWithoutASecondRetry() {
        run(20_000, false)
        state = BluetoothHeadsetNoticePolicy.userPicked(state, bluetooth = true, nowMs = now)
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

    @Test fun manualRefusalDoesNotRetryTheDeadLink() {
        HeadsetStatusRecorder.reset()
        try {
            state = BluetoothHeadsetNoticePolicy.userPicked(state, true, now)
            run(1_500, false)
            HeadsetStatusRecorder.recordAudio(10, 11, 1_100L)
            assertEquals(Notice.NOT_CONNECTED, run(4_000, false))
            assertEquals(0, retries)
        } finally {
            HeadsetStatusRecorder.reset()
        }
    }

    private val refused = HeadsetStatusRecorder.Snapshot(audioPrevious = 11, audioState = 10, audioAtMs = 1_100L)
    private fun sample(
        ms: Long, status: HeadsetStatusRecorder.Snapshot = refused, up: Boolean? = false,
        active: Boolean = true, route: AudioRoute = AudioRoute.EARPIECE
    ): BluetoothHeadsetNoticePolicy.Result {
        val (result, next) = BluetoothHeadsetNoticePolicy.tick(ms, state, up, route, active, true, status)
        state = next
        return result
    }

    @Test fun bothStreamsCanRestartHalfASecondAfterTheLastRefusalEvenOnPhoneFallback() {
        state = BluetoothHeadsetNoticePolicy.userPicked(State(), true, 0L)
        sample(0, HeadsetStatusRecorder.Snapshot())
        assertEquals(100L, sample(1_500).recheckAfterMs)
        assertFalse(sample(1_599).restore)
        val recovery = sample(1_600)
        assertTrue(recovery.restore)
        assertEquals(Notice.CONNECTING, recovery.notice)
        assertFalse(sample(2_000).restore)
        assertFalse(sample(4_000).retry)
        assertEquals(Notice.CONNECTING, sample(4_999).notice)
        assertEquals(Notice.NOT_CONNECTED, sample(5_000).notice)
        state = BluetoothHeadsetNoticePolicy.userPicked(state, true, 5_100)
        assertFalse(sample(5_600).restore)
        assertTrue(sample(6_000, refused.copy(audioAtMs = 5_500)).restore)
    }

    @Test fun androidCanRetryThirtyMillisecondsLaterOrRefuseAgain() {
        state = BluetoothHeadsetNoticePolicy.userPicked(State(), true, 100L)
        assertFalse(sample(1_110).restore)
        val retry = refused.copy(audioState = 11, audioPrevious = 10, audioAtMs = 1_130)
        assertFalse(sample(1_650, retry).restore)
        assertFalse(sample(1_700, refused.copy(scoAtMs = 1_130, scoState = 2)).restore)
        val second = refused.copy(audioAtMs = 1_800)
        assertFalse(sample(2_299, second).restore)
        assertTrue(sample(2_300, second).restore)
    }

    @Test fun oldOrSimultaneousFailureCannotRestoreEvenAtTimeout() {
        for (tap in listOf(1_100L, 1_101L)) {
            state = BluetoothHeadsetNoticePolicy.userPicked(State(), true, tap)
            val stale = refused.copy(scoState = 0, scoAtMs = 1_000, connectionState = 0, connectionAtMs = 300)
            assertFalse(sample(2_000, stale).restore)
            assertTrue(sample(6_000, stale).retry)
            assertFalse(sample(7_000, stale).restore)
        }
    }

    @Test fun earlyRecoveryNeedsALiveManualAttemptAndARefusedLink() {
        val tap = BluetoothHeadsetNoticePolicy.userPicked(State(), true, 100)
        for (status in listOf(refused.copy(audioPrevious = 12), refused.copy(audioAtMs = null),
            refused.copy(audioState = 12), refused.copy(scoAtMs = 1_300, scoState = 1))) {
            state = tap
            assertFalse(sample(1_700, status).restore)
        }
        state = tap
        assertFalse(sample(1_700, up = null).restore)
        assertFalse(sample(1_700, up = true).restore)
        assertFalse(sample(1_800).restore)
        assertEquals(Notice.LOST, sample(3_000).notice)
        state = tap
        assertFalse(sample(1_700, active = false).restore)
        state = tap
        assertFalse(sample(1_700, route = AudioRoute.SPEAKER).restore)
        state = BluetoothHeadsetNoticePolicy.userPicked(tap, false, 1_200)
        assertFalse(sample(1_700).restore)
    }

    @Test fun automaticCallStillRetriesAtFourAndRestoresAtFive() {
        state = BluetoothHeadsetNoticePolicy.markBluetoothRequested(State())
        sample(0, HeadsetStatusRecorder.Snapshot())
        assertFalse(sample(1_600).restore)
        assertTrue(sample(4_000).retry)
        assertFalse(sample(4_999).restore)
        assertTrue(sample(5_000).restore)
    }

    @Test fun refusalJustBeforeFourSecondsBlocksRetryDuringSettle() {
        state = BluetoothHeadsetNoticePolicy.userPicked(State(), true, 0)
        sample(0, HeadsetStatusRecorder.Snapshot())
        val late = refused.copy(audioAtMs = 3_900)
        assertFalse(sample(4_000, late).retry)
        assertTrue(sample(4_400, late).restore)
    }
}
