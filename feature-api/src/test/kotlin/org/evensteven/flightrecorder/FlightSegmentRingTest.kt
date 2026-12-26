package org.evensteven.flightrecorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Segment-ring tests (issue #744 slice 1, spec B.3): caps oldest-first delete
 * by total and by age with a fake clock, segment naming, delete-all.
 */
class FlightSegmentRingTest {

    private class FakeClock(var nowMs: Long) : FlightClock {
        override fun nowMs(): Long = nowMs
    }

    private fun dir(name: String): File {
        val d = File("/var/tmp/opencode/flightrecorder-test", name)
        d.mkdirs()
        for (f in d.listFiles() ?: emptyArray()) f.delete()
        return d
    }

    @Test
    fun segments_named_fr_boot_firstSeq_jsonl_one_mib_each() {
        val d = dir("names")
        val clock = FakeClock(1000L)
        val ring = FlightSegmentRing(d, clock)
        ring.append(7L, 100L, "{\"a\":1}")
        ring.append(7L, 100L, "{\"a\":2}")
        val files = ring.segments()
        assertEquals(1, files.size)
        assertTrue(files[0].name == "fr-7-100.jsonl")
        assertEquals(1, d.listFiles()!!.count { it.name.endsWith(".jsonl") })
    }

    @Test
    fun total_cap_deletes_oldest_first() {
        val d = dir("total")
        val clock = FakeClock(5000L)
        val ring = FlightSegmentRing(d, clock, FlightCaps(maxTotalBytes = 400L, maxSegmentAgeMs = Long.MAX_VALUE))
        for (seq in listOf(10L, 20L, 30L, 40L, 50L)) {
            File(d, "fr-1-$seq.jsonl").writeText("y".repeat(200))
        }
        ring.enforceCaps()
        val segs = ring.segments()
        assertTrue(ring.totalBytes() <= 400L)
        val firstSeqs = segs.map { it.name.removePrefix("fr-1-").removeSuffix(".jsonl").toLong() }
        assertEquals(listOf(40L, 50L), firstSeqs)
    }

    @Test
    fun age_cap_deletes_oldest_when_passed_even_total_small() {
        val d = dir("age")
        val clock = FakeClock(1000L)
        val ring = FlightSegmentRing(d, clock, FlightCaps(maxTotalBytes = Long.MAX_VALUE, maxSegmentAgeMs = 1000L))
        ring.append(3L, 10L, "old") // boot change forces its own segment
        assertEquals(1, ring.segments().size)
        clock.nowMs = 2001L // age 1001 > 1000 ms cap
        ring.append(4L, 11L, "new")
        val segs = ring.segments()
        assertEquals(1, segs.size)
        assertTrue(segs[0].name == "fr-4-11.jsonl")
    }

    @Test
    fun oldest_first_order_across_boots() {
        val d = dir("boots")
        val clock = FakeClock(1000L)
        val ring = FlightSegmentRing(d, clock, FlightCaps(maxTotalBytes = 8L, maxSegmentAgeMs = Long.MAX_VALUE))
        for (name in listOf("fr-9-500.jsonl", "fr-5-300.jsonl", "fr-7-400.jsonl")) {
            File(d, name).writeText("aaaa\n")
        }
        assertEquals(
            listOf("fr-5-300.jsonl", "fr-7-400.jsonl", "fr-9-500.jsonl"),
            ring.segments().map { it.name },
        )
        ring.enforceCaps()
        assertEquals(listOf("fr-9-500.jsonl"), ring.segments().map { it.name })
    }

    @Test
    fun delete_all_removes_segments() {
        val d = dir("deleteall")
        val clock = FakeClock(1000L)
        val ring = FlightSegmentRing(d, clock)
        ring.append(1L, 1L, "x")
        ring.append(1L, 2L, "y")
        ring.deleteAll()
        assertTrue(ring.segments().isEmpty())
        assertTrue((d.listFiles() ?: emptyArray()).none { it.name.endsWith(".jsonl") })
    }

    @Test
    fun exit_traces_are_bounded_by_bytes_and_age() {
        val d = dir("traces")
        val now = 1_000_000_000_000L
        val ring = FlightSegmentRing(d, FakeClock(now))
        repeat(5) { i ->
            java.io.File(d, "exit-$i-9.trace").apply {
                writeBytes(ByteArray(3 * 1024 * 1024))
                setLastModified(now - 60_000L + i * 1000L)
            }
        }
        ring.enforceCaps()
        assertEquals(listOf("exit-3-9.trace", "exit-4-9.trace"), ring.traces().map { it.name })
        ring.traces().forEach { it.setLastModified(now - FlightCaps.MAX_AGE_MS_DEFAULT - 60_000L) }
        ring.enforceCaps()
        assertEquals(0, ring.traces().size)
    }
}
