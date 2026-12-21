package org.evensteven.phone.sms.eligibility

import android.content.Context
import android.content.Intent
import org.evensteven.phone.flightrecorder.FakeFlightPlatform
import org.evensteven.phone.flightrecorder.FlightRecorderHooks
import org.evensteven.phone.sms.flightrecorder.FlightSmsRxRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * PART C slice 1 (spec B.5): the receiver exit table. Each intent drives one
 * exit; asserts exactly one DELIVER_INTENT, exactly one terminal code (the
 * expected one) and FINISHED last. Exits behind the platform SMS decoder are
 * pinned by the static source check instead (the decoder is not mockable on
 * the host).
 */
class FlightSmsRxReceiverExitTableTest {

    private fun fakeContext(): Context = object : android.content.ContextWrapper(null) {}

    private class FakeIntent(action: String) : Intent(action) {
        private val stored = action
        override fun getAction(): String? = stored
        override fun getExtras(): android.os.Bundle? = null
        override fun getFlags(): Int = 0
        override fun getType(): String? = null
        override fun getData(): android.net.Uri? = null
    }

    private fun startCapture(root: File): FakeFlightPlatform {
        val fake = FakeFlightPlatform(root)
        FlightRecorderHooks.testPlatform = fake
        FlightRecorderHooks.start(fakeContext())
        FlightSmsRxRecorder.monoClock = { 1_000_000L }
        return fake
    }

    private fun stopCapture() {
        FlightRecorderHooks.stop()
        FlightRecorderHooks.testPlatform = null
        FlightSmsRxRecorder.monoClock = { android.os.SystemClock.elapsedRealtime() }
    }

    private fun lines(root: File): List<String> {
        val dir = File(root, "flightrecorder")
        val files = dir.listFiles()?.filter { it.name.startsWith("fr-") && it.name.endsWith(".jsonl") }.orEmpty()
        return files.sortedBy { it.name }.flatMap { it.readLines() }
    }

    private fun waitForFinish(root: File, timeoutMs: Long = 10_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (lines(root).any { it.contains("FINISHED") }) return
            Thread.sleep(50)
        }
    }

    private fun assertShape(recs: List<String>, expectedTerminal: String) {
        assertEquals(1, recs.count { it.contains("\"code\":\"DELIVER_INTENT\"") })
        assertEquals(1, recs.count { it.contains("\"code\":\"$expectedTerminal\"") })
        val finished = recs.filter { it.contains("\"code\":\"FINISHED\"") }
        assertEquals(1, finished.size)
        assertTrue(recs.last().contains("\"code\":\"FINISHED\""))
    }

    @Test
    fun wrongActionExitNotSmsAction() {
        val root = File("/var/tmp/opencode/partC-exit-${System.nanoTime()}").apply { mkdirs() }
        startCapture(root)
        try {
            val receiver = SmsDeliveryEligibilityReceiver()
            receiver.onReceive(fakeContext(), FakeIntent("android.provider.Telephony.SMS_RECEIVED"))
            waitForFinish(root)
            assertShape(lines(root), "EXIT_NOT_SMS_ACTION")
        } finally { stopCapture() }
    }

    @Test
    fun gateExceptionExit() {
        val root = File("/var/tmp/opencode/partC-gate-${System.nanoTime()}").apply { mkdirs() }
        startCapture(root)
        try {
            val receiver = SmsDeliveryEligibilityReceiver()
            receiver.onReceive(fakeContext(), FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION))
            waitForFinish(root)
            assertShape(lines(root), "EXIT_GATE_EXCEPTION")
        } finally { stopCapture() }
    }
}
