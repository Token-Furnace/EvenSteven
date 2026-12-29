package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1221: pin the real engine's refusal, no-op, and asynchronous reopen wiring. */
class MicReopenSourceTest {

    private val engine: String = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()

    private fun reopen(): String {
        val start = engine.indexOf("override fun reopenMicCapture(key: String)")
        assertTrue("production reopen override exists", start >= 0)
        val end = engine.indexOf("\n    private fun resumeAfterMicReopen", start)
        assertTrue("production reopen method has a following boundary", end > start)
        return engine.substring(start, end)
    }

    @Test
    fun reopenRefusesUnknownEndedClosedAndSdkFailure() {
        val body = reopen()
        assertTrue(body.contains("MicReopenRefusal.ENGINE_CLOSED"))
        assertTrue(body.contains("MicReopenRefusal.CALL_ENDED"))
        assertTrue(body.contains("MicReopenRefusal.UNKNOWN_CALL"))
        assertTrue(body.contains("MicReopenRefusal.SDK_ERROR"))
    }

    @Test
    fun preStreamGrantIsAcceptedWithoutStartingAnUnneededHold() {
        val body = reopen()
        assertTrue(body.contains("state != Call.State.StreamsRunning || labAudioKey != null"))
        assertTrue(body.contains("return MicReopenResult.Invoked"))
        assertTrue(body.indexOf("return MicReopenResult.Invoked") < body.indexOf("micReopen.start(key)"))
    }

    @Test
    fun streamingGrantArmsTheProductionStateMachineBeforePause() {
        val body = reopen()
        assertTrue(body.indexOf("micReopen.start(key)") < body.indexOf("call.pause()"))
        assertTrue(body.contains("micReopen.finish(key)"))
        assertTrue(body.contains("localPauseMarker.onHoldAccepted(key)"))
    }
}
