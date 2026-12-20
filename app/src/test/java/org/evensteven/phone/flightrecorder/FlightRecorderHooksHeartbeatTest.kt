package org.evensteven.phone.flightrecorder

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Spec B.7 heartbeat: state records at service-state events carry gap_ms and
 * the state fields; the derived QUIET record fires when ALL hold (in service
 * on PS, IMS network up, role held, not airplane, no DELIVER_INTENT for N
 * minutes).
 */
class FlightRecorderHooksHeartbeatTest {

    @Test
    fun stateRecordAtServiceEventAndQuietWhenAllHold() {
        val root = File("/var/tmp/opencode/flight-heartbeat-${System.nanoTime()}").apply { mkdirs() }
        val fake = FakeFlightPlatform(root)
        fake.roleHeld = true
        FlightRecorderHooks.testPlatform = fake
        try {
            FlightRecorderHooks.start(null)
            val loop = fake.loops.first()
            val latch = java.util.concurrent.CountDownLatch(1)
            loop.execute {
                fake.imsListenerRef?.onAvailable(12345L, null)
                fake.telephonyListenerRef?.onServiceStateChanged(
                    FlightServiceSummary(voiceRegistered = true, dataRegistered = true, rat = 14, smsAvailable = true),
                    emptyList(),
                )
                latch.countDown()
            }
            assertTrue(latch.await(5, java.util.concurrent.TimeUnit.SECONDS))
            // no DELIVER_INTENT for 31 minutes: quiet window
            fake.monoMs = fake.monoMs + 31 * 60 * 1000L
            FlightRecorderHooks.noteSmsRxDeliver(fake.monoMs - 31 * 60 * 1000L - 1000L)
            val triggerLatch = java.util.concurrent.CountDownLatch(1)
            loop.execute { triggerLatch.countDown() }
            assertTrue(triggerLatch.await(5, java.util.concurrent.TimeUnit.SECONDS))
            // state record trigger through an sms.rx event
            FlightRecorderHooks.record(
                org.evensteven.flightrecorder.FlightEvent(
                    seq = 0L, wall = "w", mono = fake.monoMs, boot = 7L, pid = 1,
                    src = org.evensteven.flightrecorder.FlightSource.SMS_RX,
                    code = org.evensteven.flightrecorder.SmsRxCode.EXIT_ROLE_LOST,
                    f = mapOf("reason" to "quiet-probe"),
                )
            )
            FlightRecorderHooks.stop()
            val lines = File(fake.filesDir, ".").walkTopDown()
                .filter { it.isFile && it.name.endsWith(".jsonl") }.flatMap { it.readLines() }.toList()
            val blob = lines.joinToString("\n")
            assertTrue("heartbeat state record written", blob.contains("heartbeat"))
            assertTrue("gap_ms field present", blob.contains("gap_ms"))
            assertTrue("QUIET derived record present", blob.contains("QUIET"))
        } finally {
            FlightRecorderHooks.stop()
            FlightRecorderHooks.testPlatform = null
            FlightRecorderHooks.recording = false
        }
    }
}
