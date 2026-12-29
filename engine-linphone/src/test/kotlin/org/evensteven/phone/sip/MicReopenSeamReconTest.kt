package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1249/#1564: alternate capture devices must not select the known ineffective
 * switch-and-back workaround. The production path uses the SDK pause callback
 * state machine on every supported Android version.
 */
class MicReopenSeamReconTest {

    private val engine: String = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()

    private fun reopen(): String {
        val start = engine.indexOf("override fun reopenMicCapture(key: String)")
        assertTrue("production reopen override exists", start >= 0)
        val end = engine.indexOf("\n    private fun resumeAfterMicReopen", start)
        assertTrue("production reopen method has a following boundary", end > start)
        return engine.substring(start, end)
    }

    @Test
    fun alternateDeviceNeverChangesThePauseResumeLever() {
        val body = reopen()
        assertTrue(body.contains("micReopen.start(key)"))
        assertTrue(body.contains("call.pause()"))
        assertFalse(body.contains("MicReopenLever.DEVICE_SWITCH"))
        assertFalse(body.contains("MicReopenLever.REINVITE"))
        assertFalse(body.contains("switchInputDeviceAndBack(call, key)"))
        assertFalse(engine.contains("private fun switchInputDeviceAndBack"))
        assertFalse(body.contains("hasAlternateCaptureDevice"))
    }

    @Test
    fun theReopenPathUsesTheSameSdkSeamAcrossAndroidVersions() {
        val body = reopen()
        assertFalse(body.contains("Build.VERSION.SDK_INT"))
        assertFalse(body.contains("SDK_INT"))
        assertTrue(body.contains("Call.State.StreamsRunning"))
    }
}
