package org.evensteven.phone.flightrecorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Spec B.6: every listener registered in one place (start) and unregistered in
 * stop; starting and stopping 100 times must leave the fake registries empty.
 */
class FlightRecorderHooksLeakTest {

    @Test
    fun startStopOneHundredTimesLeavesRegistriesEmpty() {
        val root = File("/var/tmp/opencode/flight-leak-${System.nanoTime()}").apply { mkdirs() }
        val fake = FakeFlightPlatform(root)
        FlightRecorderHooks.testPlatform = fake
        try {
            for (i in 1..100) {
                FlightRecorderHooks.start(null)
                assertTrue("iteration $i must be recording", FlightRecorderHooks.recording)
                FlightRecorderHooks.stop()
                assertEquals("iteration $i registries must be empty", emptySet<String>(), fake.registry)
            }
            assertEquals(emptySet<String>(), fake.registry)
        } finally {
            FlightRecorderHooks.stop()
            FlightRecorderHooks.testPlatform = null
            FlightRecorderHooks.recording = false
        }
    }
}
