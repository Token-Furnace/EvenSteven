package org.evensteven.phone.flightrecorder

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Spec B.6: listener callbacks run on the recorder loop, never on main. The
 * platform hands the loop to every registration; delivering through it must
 * land off the main thread.
 */
class FlightRecorderHooksNeverMainTest {

    @Test
    fun recorderLoopIsNotMain() {
        val root = File("/var/tmp/opencode/flight-nevermain-${System.nanoTime()}").apply { mkdirs() }
        val fake = FakeFlightPlatform(root)
        FlightRecorderHooks.testPlatform = fake
        try {
            FlightRecorderHooks.start(null)
            assertTrue(fake.loops.isNotEmpty())
            val captured = mutableListOf<String>()
            val latch = java.util.concurrent.CountDownLatch(fake.loops.size)
            fake.loops.forEach { loop ->
                loop.execute {
                    captured.add(Thread.currentThread().name)
                    latch.countDown()
                }
            }
            assertTrue(latch.await(5, java.util.concurrent.TimeUnit.SECONDS))
            captured.forEach { name ->
                assertFalse("callback thread must not be main: $name", name == "main")
            }
            assertTrue(captured.isNotEmpty())
        } finally {
            FlightRecorderHooks.stop()
            FlightRecorderHooks.testPlatform = null
            FlightRecorderHooks.recording = false
        }
    }
}
