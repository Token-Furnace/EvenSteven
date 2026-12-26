package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1221 reopen failing-first pins for the Linphone engine's capture reopen:
 * the override must exist, re-apply via the exposed SDK seam the tree already
 * uses to restart mic/player mid-call, refuse unknown/ended/closed calls, and
 * count pre-stream signalling states as invoked-noop (capture opens with the
 * grant at stream start). RED on base -> GREEN with the fix.
 */
class MicReopenSourceTest {

    private val engine: String = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()

    @Test
    fun reopenOverrideReappliesCaptureThroughExposedSdkSeam() {
        val reopen = engine.substringAfter("override fun reopenMicCapture(key: String)")
        assertTrue(reopen.contains("core.reloadSoundDevices()"))
        assertTrue(reopen.contains("core.audioRouteChanged()"))
        assertTrue(
            "the rebuild pair runs inside the lever",
            reopen.contains("rebuildCaptureByHoldResume(call, key, st)")
        )
    }

    @Test
    fun reopenRefusesUnknownEndedClosedCall() {
        val reopen = engine.substringAfter("override fun reopenMicCapture(key: String)")
        assertTrue(reopen.contains("MicReopenRefusal.UNKNOWN_CALL"))
        assertTrue(reopen.contains("MicReopenRefusal.CALL_ENDED"))
        assertTrue(reopen.contains("MicReopenRefusal.ENGINE_CLOSED"))
        assertTrue(reopen.contains("MicReopenRefusal.SDK_ERROR"))
    }

    @Test
    fun reopenOnlyReappliesWhileMediaStreaming() {
        val reopen = engine.substringAfter("override fun reopenMicCapture(key: String)")
        assertTrue(reopen.contains("Call.State.StreamsRunning"))
        assertTrue(
            "pre-stream states count as invoked-noop",
            reopen.contains("if (!streaming) return MicReopenResult.Invoked")
        )
    }
}
