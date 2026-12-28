package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1564: the media watchdog feeds the silent-microphone watch. The rule itself: SilentMicWatchTest. */
class SilentMicWiringTest {

    private val source = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
    ).first { it.exists() }.readText()

    @Test
    fun `every second of a running call is checked and a held call is not`() {
        val tick = source.substringAfter("private fun tickMediaWatchdog").substringBefore("private fun checkCallQuality")
        assertTrue(tick.substringBefore("return true").contains("silentMic.pause()"))
        assertTrue(tick.contains("reopenSilentMicrophone(info, snapshot?.soundPacketsSent)"))
    }

    @Test
    fun `muted and emergency calls are never put on hold for it`() {
        val reopen = source.substringAfter("private fun reopenSilentMicrophone").substringBefore("engine?.reopenMicCapture")
        assertTrue(reopen.contains("if (info.isMuted || !mayAppEndCall(info)) {"))
    }

    @Test
    fun `a hold that could not be ended is shown as a hold`() {
        val stuck = source.substringAfter("override fun onSipHoldNotEnded").substringBefore("/**")
        assertTrue(stuck.contains("publishConfirmedLocalHold(callKey, hold = true, late = false)"))
    }

    @Test
    fun `it waits for the permission and for the app to be on screen`() {
        val allowed = source.substringAfter("private fun microphoneAllowedNow").substringBefore("/**")
        assertTrue(allowed.contains("Manifest.permission.RECORD_AUDIO"))
        assertTrue(allowed.contains("IMPORTANCE_FOREGROUND"))
    }
}
