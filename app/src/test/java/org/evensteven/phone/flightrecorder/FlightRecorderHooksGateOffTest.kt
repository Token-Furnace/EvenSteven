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
 * Spec B.6 gate-off no-op: recorder off, feeding events produces no files and
 * no listener registrations (zero cost). Listener callbacks must be delivered
 * on the recorder loop, never main.
 */
class FlightRecorderHooksGateOffTest {

    @Test
    fun gateOffFeedingEventsProducesNothing() {
        val root = File("/var/tmp/opencode/flight-gateoff-${System.nanoTime()}").apply { mkdirs() }
        val fake = FakeFlightPlatform(root)
        FlightRecorderHooks.testPlatform = fake
        try {
            FlightRecorderHooks.recording = false
            assertFalse(FlightRecorderHooks.recording)
            repeat(20) {
                FlightRecorderHooks.record(
                    FlightEvent(
                        seq = 0L, wall = "w", mono = it.toLong(), boot = 7L, pid = 1,
                        src = FlightSource.RECORDER, code = RecorderCode.MARK, f = mapOf("i" to it),
                    )
                )
                FlightRecorderHooks.noteSmsRxDeliver(it.toLong())
            }
            assertEquals(emptySet<String>(), fake.registry)
            val dir = File(root, "flightrecorder")
            assertFalse("no flightrecorder dir when off", dir.exists())
            val threads = Thread.getAllStackTraces().keys.map { it.name }
            assertTrue("no flightrecorder thread", threads.none { it == "flightrecorder" })
        } finally {
            FlightRecorderHooks.testPlatform = null
        }
    }
}
