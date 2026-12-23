package org.evensteven.phone.flightrecorder

import org.evensteven.flightrecorder.FlightEvent
import org.evensteven.flightrecorder.FlightSource
import org.evensteven.flightrecorder.RecorderCode
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Spec B.2 timestamp rules (issue #744 slice 1): mono orders events across wall
 * clock changes, seq is strictly increasing per install and never reused, even
 * across a stop/start (the sequence store persists beside the segments).
 */
class FlightRecorderHooksMonotonicityTest {

    private fun seqOf(line: String): Long =
        Regex("\"seq\":(\\d+)").find(line)?.groupValues?.get(1)?.toLong() ?: -1L

    private fun monoOf(line: String): Long =
        Regex("\"mono\":(\\d+)").find(line)?.groupValues?.get(1)?.toLong() ?: -1L

    private fun wallOf(line: String): String? =
        Regex("\"wall\":\"([^\"]+)\"").find(line)?.groupValues?.get(1)

    private fun readAll(root: File): List<String> {
        val dir = File(root, "flightrecorder")
        if (!dir.exists()) return emptyList()
        return dir.walkTopDown().filter { it.isFile && it.name.endsWith(".jsonl") }
            .sortedBy { it.name }.flatMap { it.readLines() }.toList()
    }

    @Test
    fun monoOrdersAcrossWallChangesAndSeqNeverReused() {
        val root = File("/var/tmp/opencode/flight-mono-${System.nanoTime()}").apply { mkdirs() }
        val fake = FakeFlightPlatform(root)
        FlightRecorderHooks.testPlatform = fake
        try {
            FlightRecorderHooks.start(null)
            // wall goes backwards between events; mono keeps counting up
            fake.wallMs = 5_000_000_000L
            fake.monoMs = 10_000L
            fakeWall = fake.wallMs; fakeMono = fake.monoMs
            emit("a")
            fake.wallMs = 4_000_000_000L // wall jumped back
            fake.monoMs = 20_000L
            fakeWall = fake.wallMs; fakeMono = fake.monoMs
            emit("b")
            fake.wallMs = 3_000_000_000L
            fake.monoMs = 30_000L
            fakeWall = fake.wallMs; fakeMono = fake.monoMs
            emit("c")
            FlightRecorderHooks.stop()

            val before = readAll(root)
            val marks = before.filter { it.contains("-event") }
            assertTrue("three fed events", marks.size >= 3)
            val beforeSeqs = marks.map { seqOf(it) }
            assertTrue("seq strictly increasing", beforeSeqs == beforeSeqs.sorted().distinct())
            val monos = marks.map { monoOf(it) }
            assertTrue("mono ascending in write order", monos == monos.sorted())
            val walls = marks.mapNotNull { wallOf(it) }
            assertTrue("wall went backwards in the feed", walls[0] > walls[1] && walls[1] > walls[2])
            val maxSeqBefore = beforeSeqs.maxOrNull() ?: 0L

            // same install, restarted recorder: the store persists, seq never reused
            FlightRecorderHooks.start(null)
            fake.monoMs = 40_000L
            fakeWall = fake.wallMs; fakeMono = fake.monoMs
            emit("d")
            FlightRecorderHooks.stop()
            val after = readAll(root)
            val afterSeqs = after.map { seqOf(it) }
            assertTrue("seq still strictly increasing", afterSeqs == afterSeqs.sorted().distinct())
            val d = after.find { it.contains("d-event") }
            assertTrue("restart event present", d != null)
            val dSeq = seqOf(d!!)
            assertTrue("seq continued past restart ($dSeq vs $maxSeqBefore)", dSeq > maxSeqBefore)
        } finally {
            FlightRecorderHooks.stop()
            FlightRecorderHooks.testPlatform = null
            FlightRecorderHooks.recording = false
        }
    }

    private fun emit(tag: String) {
        FlightRecorderHooks.record(
            FlightEvent(
                seq = 0L,
                wall = org.evensteven.flightrecorder.FlightWall.formatUtcMs(fakeWall),
                mono = fakeMono,
                boot = 7L, pid = 1,
                src = FlightSource.RECORDER, code = RecorderCode.MARK,
                id = tag + "-event",
                f = mapOf("tag" to tag),
            )
        )
    }

    private var fakeWall: Long = 0L
    private var fakeMono: Long = 0L
}
