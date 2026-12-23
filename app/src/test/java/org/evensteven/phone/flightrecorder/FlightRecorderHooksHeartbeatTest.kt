package org.evensteven.phone.flightrecorder

import org.evensteven.flightrecorder.FlightEvent
import org.evensteven.flightrecorder.FlightSource
import org.evensteven.flightrecorder.PowerCode
import org.evensteven.flightrecorder.ProcCode
import org.evensteven.flightrecorder.RecorderCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import org.json.JSONObject

/**
 * Spec B.7 heartbeat: state records at service-state events carry gap_ms and
 * the state fields; the derived QUIET record fires when ALL hold (in service
 * on PS, IMS network up, role held, not airplane, no DELIVER_INTENT for N
 * minutes). gap_ms is since the previous beat; QUIET carries the last five
 * proc/power events in full.
 */
class FlightRecorderHooksHeartbeatTest {

    private fun records(root: File): List<JSONObject> {
        val dir = File(root, "flightrecorder")
        if (!dir.exists()) return emptyList()
        return dir.walkTopDown().filter { it.isFile && it.name.endsWith(".jsonl") }
            .sortedBy { it.name }.flatMap { it.readLines() }
            .map { JSONObject(it) }.toList()
    }

    private fun heartbeats(recs: List<JSONObject>): List<JSONObject> =
        recs.filter { it.getString("src") == "heartbeat" }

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
                FlightEvent(
                    seq = 0L, wall = "w", mono = fake.monoMs, boot = 7L, pid = 1,
                    src = FlightSource.SMS_RX,
                    code = org.evensteven.flightrecorder.SmsRxCode.EXIT_ROLE_LOST,
                    f = mapOf("reason" to "quiet-probe"),
                )
            )
            FlightRecorderHooks.stop()
            val recs = records(root)
            val blob = recs.joinToString("\n") { it.toString() }
            assertTrue("heartbeat state record written", blob.contains("heartbeat"))
            assertTrue("gap_ms field present", blob.contains("gap_ms"))
            assertTrue("QUIET derived record present", blob.contains("QUIET"))
            val quiet = heartbeats(recs).filter { it.getString("code") == "QUIET" }
            assertTrue("QUIET record exists", quiet.isNotEmpty())
            val q = quiet.first().getJSONObject("f")
            // B.7 state fields
            for (field in listOf(
                    "trigger", "gap_ms", "voice_registered", "data_registered", "rat", "sms_service",
                    "ims_up", "role_held", "default_sms_sub", "default_sms_package", "doze_deep",
                    "doze_light", "battery_saver", "standby_bucket", "background_restricted",
                    "exempt_battery_opt", "proc_importance", "raw_rows", "raw_oldest_age_ms",
                    "since_last_rx_ms", "since_last_tx_ok_ms", "drops", "cell")) {
                assertTrue("QUIET carries $field", q.has(field))
            }
        } finally {
            FlightRecorderHooks.stop()
            FlightRecorderHooks.testPlatform = null
            FlightRecorderHooks.recording = false
        }
    }

    /** Release builds have no SMS state reader: say "unavailable", never "role not held". */
    @Test
    fun unreadableSmsStateIsRecordedAsUnavailable() {
        val root = File("/var/tmp/opencode/flight-unavailable-${System.nanoTime()}").apply { mkdirs() }
        val fake = FakeFlightPlatform(root)
        fake.smsStateReadable = false
        fake.raw = FlightRawSnapshot.UNAVAILABLE
        FlightRecorderHooks.testPlatform = fake
        try {
            FlightRecorderHooks.start(null)
            emitMark(fake)
            FlightRecorderHooks.beat()
            FlightRecorderHooks.stop()
            val recs = records(root)
            val beats = heartbeats(recs)
            assertTrue("state records written", beats.size >= 2)
            for (beat in beats) {
                val f = beat.getJSONObject("f")
                assertEquals("unavailable", f.get("role_held"))
                assertEquals("unavailable", f.get("default_sms_package"))
                assertTrue("raw_rows is not a false zero", f.isNull("raw_rows"))
                assertEquals("unavailable", f.get("raw_error"))
            }
            val codes = recs.map { it.getString("code") }
            for (code in listOf("ROLE_LOST", "ROLE_HELD", "DEFAULT_SMS_PACKAGE_CHANGED")) {
                assertFalse("no $code without an answer", codes.contains(code))
            }
        } finally {
            FlightRecorderHooks.stop()
            FlightRecorderHooks.testPlatform = null
            FlightRecorderHooks.recording = false
        }
    }

    /** The reader is compiled into smsRoleProof builds and into no other build. */
    @Test
    fun smsStateReaderExistsOnlyInProofBuilds() {
        val reader = FlightSmsStateReader.load(javaClass.classLoader)
        assertEquals(org.evensteven.phone.BuildConfig.SMS_ROLE_PROOF, reader != null)
    }

    @Test
    fun gapMsIsSincePreviousBeatAndStateFieldsTracked() {
        val root = File("/var/tmp/opencode/flight-gap-${System.nanoTime()}").apply { mkdirs() }
        val fake = FakeFlightPlatform(root)
        FlightRecorderHooks.testPlatform = fake
        try {
            FlightRecorderHooks.start(null)
            val startMono = fake.monoMs
            emitMark(fake)
            fake.monoMs = fake.monoMs + 5_000L
            emitMark(fake)
            FlightRecorderHooks.stop()
            val beats = heartbeats(records(root))
            assertTrue("state records written", beats.size >= 2)
            val second = beats.last()
            assertEquals(5_000L, second.getJSONObject("f").getLong("gap_ms"))
            assertEquals("sms-rx", second.getJSONObject("f").getString("trigger"))
        } finally {
            FlightRecorderHooks.stop()
            FlightRecorderHooks.testPlatform = null
            FlightRecorderHooks.recording = false
        }
    }

    @Test
    fun quietCarriesLastFiveProcPowerInFull() {
        val root = File("/var/tmp/opencode/flight-quietring-${System.nanoTime()}").apply { mkdirs() }
        val fake = FakeFlightPlatform(root)
        fake.roleHeld = true
        FlightRecorderHooks.testPlatform = fake
        try {
            FlightRecorderHooks.start(null)
            val loop = fake.loops.first()
            val latch = java.util.concurrent.CountDownLatch(1)
            loop.execute {
                fake.imsListenerRef?.onAvailable(1L, null)
                fake.telephonyListenerRef?.onServiceStateChanged(
                    FlightServiceSummary(dataRegistered = true), emptyList())
                latch.countDown()
            }
            assertTrue(latch.await(5, java.util.concurrent.TimeUnit.SECONDS))
            for (i in 1..6) {
                FlightRecorderHooks.record(
                    FlightEvent(seq = 0L, wall = "w", mono = fake.monoMs + i, boot = 7L, pid = 1,
                        src = FlightSource.PROC, code = ProcCode.EXIT,
                        f = mapOf("proc_i" to i)))
            }
            fake.monoMs = fake.monoMs + 31 * 60 * 1000L
            FlightRecorderHooks.noteSmsRxDeliver(fake.monoMs - 31 * 60 * 1000L - 1000L)
            FlightRecorderHooks.record(
                FlightEvent(seq = 0L, wall = "w", mono = fake.monoMs, boot = 7L, pid = 1,
                    src = FlightSource.SMS_RX,
                    code = org.evensteven.flightrecorder.SmsRxCode.EXIT_ROLE_LOST,
                    f = mapOf("probe" to true)))
            FlightRecorderHooks.stop()
            val quiet = heartbeats(records(root)).filter { it.getString("code") == "QUIET" }
            assertTrue("QUIET fired", quiet.isNotEmpty())
            val carried = quiet.first().getJSONObject("f").getJSONArray("proc_power_last")
            assertEquals("last five carried", 5, carried.length())
            val seqs = (0 until carried.length()).map { carried.getJSONObject(it).getJSONObject("f").getInt("proc_i") }
            assertEquals(listOf(2, 3, 4, 5, 6), seqs)
        } finally {
            FlightRecorderHooks.stop()
            FlightRecorderHooks.testPlatform = null
            FlightRecorderHooks.recording = false
        }
    }

    @Test
    fun quietThresholdAndEveryConditionGates() {
        val root = File("/var/tmp/opencode/flight-quietcond-${System.nanoTime()}").apply { mkdirs() }
        fun fresh(): FakeFlightPlatform {
            val f = FakeFlightPlatform(root)
            FlightRecorderHooks.testPlatform = f
            FlightRecorderHooks.start(null)
            return f
        }
        fun quietCodes(): List<String> {
            val recs = records(root)
            FlightRecorderHooks.stop()
            FlightRecorderHooks.testPlatform = null
            FlightRecorderHooks.recording = false
            return heartbeats(recs).map { it.getString("code") }
        }
        try {
            // below the N-minute threshold nothing is QUIET even when all else holds
            var fake = fresh()
            fake.roleHeld = true
            fake.imsUpPoll = true
            fake.airplane = false
            val loop = fake.loops.first()
            val latch = java.util.concurrent.CountDownLatch(1)
            loop.execute {
                fake.telephonyListenerRef?.onServiceStateChanged(
                    FlightServiceSummary(dataRegistered = true), emptyList())
                latch.countDown()
            }
            assertTrue(latch.await(5, java.util.concurrent.TimeUnit.SECONDS))
            fake.monoMs = fake.monoMs + 29 * 60 * 1000L
            FlightRecorderHooks.noteSmsRxDeliver(fake.monoMs - 29 * 60 * 1000L - 1000L)
            FlightRecorderHooks.record(FlightEvent(seq = 0L, wall = "w", mono = fake.monoMs, boot = 7L, pid = 1,
                src = FlightSource.SMS_RX, code = org.evensteven.flightrecorder.SmsRxCode.EXIT_ROLE_LOST,
                f = mapOf("p" to 1)))
            assertFalse("29 min below threshold is not QUIET", quietCodes().contains("QUIET"))

            // airplane mode blocks QUIET
            fake = fresh()
            fake.roleHeld = true
            fake.imsUpPoll = true
            fake.airplane = true
            val loop2 = fake.loops.first()
            val latch2 = java.util.concurrent.CountDownLatch(1)
            loop2.execute {
                fake.telephonyListenerRef?.onServiceStateChanged(
                    FlightServiceSummary(dataRegistered = true), emptyList())
                latch2.countDown()
            }
            assertTrue(latch2.await(5, java.util.concurrent.TimeUnit.SECONDS))
            fake.monoMs = fake.monoMs + 31 * 60 * 1000L
            FlightRecorderHooks.noteSmsRxDeliver(fake.monoMs - 31 * 60 * 1000L - 1000L)
            FlightRecorderHooks.record(FlightEvent(seq = 0L, wall = "w", mono = fake.monoMs, boot = 7L, pid = 1,
                src = FlightSource.SMS_RX, code = org.evensteven.flightrecorder.SmsRxCode.EXIT_ROLE_LOST,
                f = mapOf("p" to 2)))
            assertFalse("airplane blocks QUIET", quietCodes().contains("QUIET"))

            // IMS down blocks QUIET
            fake = fresh()
            fake.roleHeld = true
            fake.imsUpPoll = false
            fake.airplane = false
            val loop3 = fake.loops.first()
            val latch3 = java.util.concurrent.CountDownLatch(1)
            loop3.execute {
                fake.telephonyListenerRef?.onServiceStateChanged(
                    FlightServiceSummary(dataRegistered = true), emptyList())
                latch3.countDown()
            }
            assertTrue(latch3.await(5, java.util.concurrent.TimeUnit.SECONDS))
            fake.monoMs = fake.monoMs + 31 * 60 * 1000L
            FlightRecorderHooks.noteSmsRxDeliver(fake.monoMs - 31 * 60 * 1000L - 1000L)
            FlightRecorderHooks.record(FlightEvent(seq = 0L, wall = "w", mono = fake.monoMs, boot = 7L, pid = 1,
                src = FlightSource.SMS_RX, code = org.evensteven.flightrecorder.SmsRxCode.EXIT_ROLE_LOST,
                f = mapOf("p" to 3)))
            assertFalse("ims down blocks QUIET", quietCodes().contains("QUIET"))

            // role not held blocks QUIET
            fake = fresh()
            fake.roleHeld = false
            fake.imsUpPoll = true
            fake.airplane = false
            val loop4 = fake.loops.first()
            val latch4 = java.util.concurrent.CountDownLatch(1)
            loop4.execute {
                fake.telephonyListenerRef?.onServiceStateChanged(
                    FlightServiceSummary(dataRegistered = true), emptyList())
                latch4.countDown()
            }
            assertTrue(latch4.await(5, java.util.concurrent.TimeUnit.SECONDS))
            fake.monoMs = fake.monoMs + 31 * 60 * 1000L
            FlightRecorderHooks.noteSmsRxDeliver(fake.monoMs - 31 * 60 * 1000L - 1000L)
            FlightRecorderHooks.record(FlightEvent(seq = 0L, wall = "w", mono = fake.monoMs, boot = 7L, pid = 1,
                src = FlightSource.SMS_RX, code = org.evensteven.flightrecorder.SmsRxCode.EXIT_ROLE_LOST,
                f = mapOf("p" to 4)))
            assertFalse("role lost blocks QUIET", quietCodes().contains("QUIET"))

            // PS not in service blocks QUIET
            fake = fresh()
            fake.roleHeld = true
            fake.imsUpPoll = true
            fake.airplane = false
            val loop5 = fake.loops.first()
            val latch5 = java.util.concurrent.CountDownLatch(1)
            loop5.execute {
                fake.telephonyListenerRef?.onServiceStateChanged(
                    FlightServiceSummary(dataRegistered = false), emptyList())
                latch5.countDown()
            }
            assertTrue(latch5.await(5, java.util.concurrent.TimeUnit.SECONDS))
            fake.monoMs = fake.monoMs + 31 * 60 * 1000L
            FlightRecorderHooks.noteSmsRxDeliver(fake.monoMs - 31 * 60 * 1000L - 1000L)
            FlightRecorderHooks.record(FlightEvent(seq = 0L, wall = "w", mono = fake.monoMs, boot = 7L, pid = 1,
                src = FlightSource.SMS_RX, code = org.evensteven.flightrecorder.SmsRxCode.EXIT_ROLE_LOST,
                f = mapOf("p" to 5)))
            assertFalse("ps not registered blocks QUIET", quietCodes().contains("QUIET"))
        } finally {
            FlightRecorderHooks.stop()
            FlightRecorderHooks.testPlatform = null
            FlightRecorderHooks.recording = false
        }
    }

    private fun emitMark(fake: FakeFlightPlatform) {
        FlightRecorderHooks.record(
            FlightEvent(seq = 0L, wall = "w", mono = fake.monoMs, boot = 7L, pid = 1,
                src = FlightSource.SMS_RX,
                code = org.evensteven.flightrecorder.SmsRxCode.EXIT_ROLE_LOST,
                f = mapOf("tag" to "beat-probe")))
    }
}
