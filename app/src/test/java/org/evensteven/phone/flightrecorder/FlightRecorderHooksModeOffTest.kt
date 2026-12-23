package org.evensteven.phone.flightrecorder

import org.evensteven.flightrecorder.FlightEvent
import org.evensteven.flightrecorder.FlightSource
import org.evensteven.flightrecorder.RecorderCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Spec B.6 mode-off rules on the hooks seam (issue #744 slice 1): with the
 * recorder off the entry points are one boolean check - zero registrations,
 * no file under filesDir/flightrecorder, no thread named flightrecorder.
 */
class FlightRecorderHooksModeOffTest {

    private fun fresh(): Pair<FakeFlightPlatform, File> {
        val dir = File("/var/tmp/opencode/flight-modeoff-${System.nanoTime()}").apply { mkdirs() }
        val fake = FakeFlightPlatform(dir)
        FlightRecorderHooks.testPlatform = fake
        FlightRecorderHooks.recording = false
        return fake to dir
    }

    @Test
    fun modeOffEntryPointsAreOneBooleanCheck() {
        val (fake, dir) = fresh()
        try {
            assertFalse(FlightRecorderHooks.recording)
            FlightRecorderHooks.record(
                FlightEvent(
                    seq = 0L,
                    wall = "2026-12-20T00:00:00.000Z",
                    mono = 1L,
                    boot = 7L,
                    pid = 1,
                    src = FlightSource.RECORDER,
                    code = RecorderCode.MARK,
                    f = mapOf("x" to 1),
                )
            )
            FlightRecorderHooks.noteSmsRxDeliver(1234L)
            assertEquals(emptySet<String>(), fake.registry)
            val under = dir.listFiles() ?: emptyArray()
            assertTrue("no flightrecorder dir content expected, got ${under.map { it.name }}",
                under.none { it.name == "flightrecorder" })
            val threads = Thread.getAllStackTraces().keys.map { it.name }
            assertTrue("no flightrecorder thread", threads.none { it == "flightrecorder" })
        } finally {
            FlightRecorderHooks.testPlatform = null
        }
    }

    @Test
    fun damagedSequenceStoreLosesTheRecordingNotTheProcess() {
        val (_, dir) = fresh()
        try {
            File(dir, "flightrecorder").apply { mkdirs() }.resolve("seq.store").writeText("")
            FlightRecorderHooks.setMode(true, null) // must not throw
            assertFalse(FlightRecorderHooks.recording)
        } finally {
            FlightRecorderHooks.setMode(false, null)
            FlightRecorderHooks.testPlatform = null
        }
    }
}
