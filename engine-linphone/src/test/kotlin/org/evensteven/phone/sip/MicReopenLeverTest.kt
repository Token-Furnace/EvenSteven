package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #1249mic2 pure-seam pins for the lever selection (luna-pipe patch, test+seam
 * only): micReopenLever(streaming, sdkInt, hasAlternateCaptureDevice) must
 * select !streaming -> NONE; API 30 (Android-11 floor) -> PAUSE_RESUME regardless
 * of an alternate capture device; API 31+ -> DEVICE_SWITCH when an alternate
 * record-capable capture device exists, else REINVITE as the fallback.
 * Pure seam: the selection function alone, no engine wiring.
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
    fun api31PlusSelectsDeviceSwitchWithAlternateElseReinvite() {
        assertEquals(MicReopenLever.DEVICE_SWITCH, micReopenLever(streaming = true, sdkInt = 31, hasAlternateCaptureDevice = true))
        assertEquals(MicReopenLever.REINVITE, micReopenLever(streaming = true, sdkInt = 31, hasAlternateCaptureDevice = false))
        assertEquals(MicReopenLever.DEVICE_SWITCH, micReopenLever(streaming = true, sdkInt = 36, hasAlternateCaptureDevice = true))
        assertEquals(MicReopenLever.REINVITE, micReopenLever(streaming = true, sdkInt = 36, hasAlternateCaptureDevice = false))
    }
}
