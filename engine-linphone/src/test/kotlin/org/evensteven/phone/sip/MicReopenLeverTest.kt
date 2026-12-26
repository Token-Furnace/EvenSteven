package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #1249mic2 pure-seam pins for the lever selection (luna-pipe patch lineage,
 * RECONCILED; assertion helper lives in test source MicReopenLeverSeam):
 * micReopenLever(streaming, sdkInt, hasAlternateCaptureDevice) is
 * API-independent — !streaming -> NONE; streaming -> PAUSE_RESUME on every API
 * level and every alternate-device state (the proven lever universal per the
 * Android-11 floor-pin; the device-proven FAIL branches DEVICE_SWITCH /
 * REINVITE are gone). Pure seam: the selection function alone, no engine wiring.
 */
class MicReopenLeverTest {

    @Test
    fun notStreamingSelectsNoneRegardlessOfApiAndAlternate() {
        assertEquals(MicReopenLever.NONE, micReopenLever(streaming = false, sdkInt = 30, hasAlternateCaptureDevice = true))
        assertEquals(MicReopenLever.NONE, micReopenLever(streaming = false, sdkInt = 30, hasAlternateCaptureDevice = false))
        assertEquals(MicReopenLever.NONE, micReopenLever(streaming = false, sdkInt = 36, hasAlternateCaptureDevice = true))
        assertEquals(MicReopenLever.NONE, micReopenLever(streaming = false, sdkInt = 36, hasAlternateCaptureDevice = false))
    }

    @Test
    fun api30FloorSelectsPauseResumeRegardlessOfAlternate() {
        // Android-11 floor (API 30): the proven lever regardless of an alternate
        // capture device.
        assertEquals(MicReopenLever.PAUSE_RESUME, micReopenLever(streaming = true, sdkInt = 30, hasAlternateCaptureDevice = true))
        assertEquals(MicReopenLever.PAUSE_RESUME, micReopenLever(streaming = true, sdkInt = 30, hasAlternateCaptureDevice = false))
    }

    @Test
    fun apiIndependentUniversalPauseResumeAboveFloor() {
        // RECONCILED: API 31+ must keep the proven PAUSE_RESUME lever — the
        // DEVICE_SWITCH-when-alternate / REINVITE-fallback branches are rejected
        // per device evidence (round-1 switch-and-back FAIL S25 3-of-3 then
        // 2-of-2 notice-gone-0-packets; Android-11 0 packets 2-of-2), so an
        // API31+ alternate-device grant still selects PAUSE_RESUME universal.
        assertEquals(MicReopenLever.PAUSE_RESUME, micReopenLever(streaming = true, sdkInt = 31, hasAlternateCaptureDevice = true))
        assertEquals(MicReopenLever.PAUSE_RESUME, micReopenLever(streaming = true, sdkInt = 31, hasAlternateCaptureDevice = false))
        assertEquals(MicReopenLever.PAUSE_RESUME, micReopenLever(streaming = true, sdkInt = 36, hasAlternateCaptureDevice = true))
        assertEquals(MicReopenLever.PAUSE_RESUME, micReopenLever(streaming = true, sdkInt = 36, hasAlternateCaptureDevice = false))
    }
}
