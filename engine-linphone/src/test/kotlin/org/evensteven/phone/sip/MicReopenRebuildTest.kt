package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1249/#1564: the production lever asks the core to pause, then the Paused
 * callback drives the fake-tested resume state machine. Sound-count evidence,
 * not Invoked, decides whether the microphone actually reopened.
 */
class MicReopenRebuildTest {

    private val engine: String = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()

    private fun part(from: String, to: String): String {
        val start = engine.indexOf(from)
        assertTrue("missing production entry: $from", start >= 0)
        val end = engine.indexOf(to, start + from.length)
        assertTrue("missing production boundary: $to", end > start)
        return engine.substring(start, end)
    }

    @Test
    fun acceptedGrantStartsTheAsyncHoldAndReturnsOnlyAfterPauseAcceptance() {
        val reopen = part("override fun reopenMicCapture(key: String)", "private fun resumeAfterMicReopen")
        val start = reopen.indexOf("micReopen.start(key)")
        val pause = reopen.indexOf("call.pause()")
        val invoked = reopen.lastIndexOf("return MicReopenResult.Invoked")
        assertTrue("the state machine is armed before the hold request", start >= 0 && pause > start)
        assertTrue("Invoked follows the accepted hold request", invoked > pause)
        assertFalse("resume is callback-driven, not synchronous in the grant seam", reopen.contains("call.resume()"))
    }

    @Test
    fun refusedPauseClearsThePendingHoldAndReturnsSdkError() {
        val reopen = part("override fun reopenMicCapture(key: String)", "private fun resumeAfterMicReopen")
        val refused = reopen.substringAfter("if (runCatching { call.pause() }.getOrDefault(-1) != 0)")
        assertTrue(refused.contains("micReopen.finish(key)"))
        assertTrue(refused.contains("MicReopenResult.Refused(MicReopenRefusal.SDK_ERROR)"))
    }

    @Test
    fun alreadyHeldPreStreamAndLabAudioCallsDoNotStartAnotherHold() {
        val reopen = part("override fun reopenMicCapture(key: String)", "private fun resumeAfterMicReopen")
        val skip = reopen.substringAfter("if (state != Call.State.StreamsRunning || labAudioKey != null)")
            .substringBefore("micReopen.start(key)")
        assertTrue(skip.contains("return MicReopenResult.Invoked"))
        assertFalse(skip.contains("call.pause()"))
    }

    @Test
    fun pausedCallbackDrivesResumeAndSettledStreamEndsTheInternalHold() {
        val paused = part("Call.State.Paused -> {", "Call.State.PausedByRemote -> {")
        assertTrue(paused.contains("micReopen.onPaused(key)"))
        val running = part("if (state == Call.State.StreamsRunning) {", "bindTap(key, call)")
        assertTrue(running.contains("micReopen.finish(key)"))
    }

    @Test
    fun userHoldTakesOwnershipBeforeIssuingAnotherPause() {
        val hold = part("override fun setHold", "override fun canUseVideo")
        val takeover = hold.substringAfter("if (hold && micReopen.isRunning(key))")
            .substringBefore("val result = runCatching")
        assertTrue(takeover.contains("micReopen.finish(key)"))
        assertTrue(takeover.contains("return true"))
    }

    @Test
    fun theReopenPathDoesNotLogDeviceNamesOrIds() {
        val reopen = part("override fun reopenMicCapture(key: String)", "override fun canHold")
        assertFalse(reopen.contains("deviceName"))
        assertFalse(reopen.contains(".id}"))
        assertFalse(reopen.contains("inputAudioDevice"))
    }

    @Test
    fun theProductionLeverHasNoAndroidVersionGate() {
        val reopen = part("override fun reopenMicCapture(key: String)", "private fun resumeAfterMicReopen")
        assertFalse(reopen.contains("Build.VERSION"))
        assertFalse(reopen.contains("SDK_INT"))
        assertTrue(reopen.contains("call.pause()"))
    }
}
