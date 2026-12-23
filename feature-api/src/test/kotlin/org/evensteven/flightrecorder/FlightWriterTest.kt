package org.evensteven.flightrecorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Writer tests (issue #744 slice 1, spec B.3): bounded queue drop counter +
 * recorder/DROPPED next written record, fsync-on-rx honoured (fake counter),
 * call order preserved single thread, flush triggers.
 */
class FlightWriterTest {

    private class FakeClock(var nowMs: Long) : FlightClock {
        override fun nowMs(): Long = nowMs
    }

    private class CountingFsync : FlightFsync {
        var calls = 0
        val files = mutableListOf<File>()
        override fun fsync(file: File) {
            calls++
            files.add(file)
        }
    }

    private class IncStore : SequenceStore {
        var next = 0L
        override fun next(): Long = ++next
    }

    private class CannedStore(private val values: LongArray) : SequenceStore {
        private var i = 0
        override fun next(): Long = values[i++]
    }

    private fun dir(name: String): File {
        val d = File("/var/tmp/opencode/flightrecorder-test", name)
        d.mkdirs()
        for (f in d.listFiles() ?: emptyArray()) f.delete()
        return d
    }

    private fun ev(id: String, src: FlightSource = FlightSource.SMS_RX, code: FlightCode = SmsRxCode.DELIVER_INTENT) =
        FlightEvent(seq = 0L, wall = "2026-12-20T17:05:23.412Z", mono = 1L, boot = 7L, pid = 99,
            src = src, code = code, id = id, f = mapOf("k" to id))

    private fun readLines(d: File): List<String> =
        (d.listFiles() ?: emptyArray()).filter { it.name.endsWith(".jsonl") }
            .sortedBy { it.name }.flatMap {
                // the writer may delete the oldest segment between listing and reading it
                try {
                    it.readLines()
                } catch (e: java.io.FileNotFoundException) {
                    if (it.exists()) throw e
                    emptyList()
                }
            }

    private fun waitFor(block: () -> Boolean) {
        var waited = 0
        while (!block() && waited < 4000) {
            Thread.sleep(50)
            waited += 50
        }
    }

    @Test
    fun queue_full_drops_counted_and_next_written_record_is_dropped() {
        val d = dir("drop")
        val fsync = CountingFsync()
        val writer = FlightWriter(d, boot = 7L, pid = 99, sequenceStore = IncStore(),
            fsync = fsync, queueCapacity = 4, flushIntervalMs = 10, flushEventCount = 1000)
        val accepted = mutableListOf<Boolean>()
        for (i in 1..10) accepted.add(writer.offer(ev("e$i")))
        assertEquals(4, accepted.count { it })
        assertEquals(6, writer.droppedCount())
        writer.start()
        writer.stop()
        val lines = readLines(d)
        assertEquals(5, lines.size)
        val first = FlightCodec.parse(lines[0])
        assertEquals(FlightSource.RECORDER, first.src)
        assertEquals(RecorderCode.DROPPED, first.code)
        assertEquals(6L, first.f["n"])
        val seqs = lines.map { FlightCodec.parse(it).seq }
        assertEquals(seqs.sorted(), seqs)
        assertEquals(listOf("e1", "e2", "e3", "e4"), lines.drop(1).map { FlightCodec.parse(it).id })
    }

    @Test
    fun fsync_on_rx_honoured_fake_counter_urgent_sources() {
        val d = dir("fsync")
        val fsync = CountingFsync()
        val writer = FlightWriter(d, boot = 7L, pid = 99, sequenceStore = IncStore(),
            fsync = fsync, queueCapacity = 64, flushIntervalMs = 10, flushEventCount = 10_000)
        writer.start()
        writer.offer(ev("rx", FlightSource.SMS_RX, SmsRxCode.STORED))
        // the fsync happens at once on the writer, before any stop/drain: prove it
        waitFor { fsync.calls >= 1 }
        writer.offer(ev("proc", FlightSource.PROC, ProcCode.EXIT))
        waitFor { fsync.calls >= 2 }
        writer.offer(ev("beat", FlightSource.HEARTBEAT, HeartbeatCode.BEAT))
        writer.stop()
        // urgent: sms.rx and proc -> one fsync each at once; heartbeat is not urgent
        assertEquals(2, fsync.calls)
        assertTrue(fsync.files.all { it.name.startsWith("fr-") })
    }

    @Test
    fun writer_preserves_call_order_single_thread() {
        val d = dir("order")
        val writer = FlightWriter(d, boot = 7L, pid = 99, sequenceStore = CannedStore(longArrayOf(100L, 200L, 300L)),
            fsync = CountingFsync(), queueCapacity = 64, flushIntervalMs = 10, flushEventCount = 1)
        writer.offer(ev("A"))
        writer.offer(ev("B"))
        writer.offer(ev("C"))
        writer.start()
        writer.stop()
        val lines = readLines(d)
        assertEquals(3, lines.size)
        val ids = lines.map { FlightCodec.parse(it).id }
        assertEquals(listOf("A", "B", "C"), ids)
        val seqs = lines.map { FlightCodec.parse(it).seq }
        assertEquals(listOf(100L, 200L, 300L), seqs)
    }

    @Test
    fun flush_event_count_trigger_and_explicit_flush() {
        val d = dir("flushcount")
        val fsync = CountingFsync()
        val writer = FlightWriter(d, boot = 7L, pid = 99, sequenceStore = IncStore(),
            fsync = fsync, queueCapacity = 64, flushIntervalMs = 10, flushEventCount = 2)
        writer.start()
        writer.offer(ev("n1", FlightSource.HEARTBEAT, HeartbeatCode.BEAT))
        writer.offer(ev("n2", FlightSource.HEARTBEAT, HeartbeatCode.BEAT))
        // flushEventCount=2 -> flushed while running; no fsync for non-urgent
        waitFor { readLines(d).size >= 2 }
        val before = readLines(d)
        assertEquals(2, before.size)
        assertEquals(0, fsync.calls)
        writer.offer(ev("n3", FlightSource.HEARTBEAT, HeartbeatCode.BEAT))
        writer.flush()
        waitFor { readLines(d).size >= 3 }
        val after = readLines(d)
        assertEquals(3, after.size)
        writer.stop()
    }

    @Test
    fun idle_flush_timer_honoured_injectable_trigger() {
        val d = dir("idletimer")
        val writer = FlightWriter(d, boot = 7L, pid = 99, sequenceStore = IncStore(),
            fsync = CountingFsync(), queueCapacity = 64, flushIntervalMs = 50, flushEventCount = 10_000)
        writer.start()
        writer.offer(ev("idle", FlightSource.HEARTBEAT, HeartbeatCode.BEAT))
        waitFor { readLines(d).isNotEmpty() }
        assertTrue(readLines(d).isNotEmpty())
        writer.stop()
    }

    @Test
    fun production_writer_rolls_segments_at_one_mib() {
        val d = dir("roll")
        val writer = FlightWriter(d, boot = 7L, pid = 99, sequenceStore = IncStore(),
            fsync = CountingFsync(), queueCapacity = 64, flushIntervalMs = 10, flushEventCount = 10_000)
        writer.start()
        val big = "x".repeat(600_000)
        writer.offer(ev("big1", FlightSource.HEARTBEAT, HeartbeatCode.BEAT).copy(f = mapOf("pad" to big)))
        writer.offer(ev("big2", FlightSource.HEARTBEAT, HeartbeatCode.BEAT).copy(f = mapOf("pad" to big)))
        writer.offer(ev("small", FlightSource.HEARTBEAT, HeartbeatCode.BEAT))
        waitFor { readLines(d).size >= 3 }
        writer.stop()
        val segs = (d.listFiles() ?: emptyArray()).filter { it.name.startsWith("fr-") && it.name.endsWith(".jsonl") }
            .sortedBy { it.name }
        assertTrue("rolled into several segments", segs.size >= 2)
        val seqs = segs.flatMap { it.readLines() }.map { FlightCodec.parse(it).seq }
        assertEquals(seqs.sorted(), seqs)
        val names = segs.map { it.name }
        assertEquals(names.sorted(), names)
        assertTrue("every segment at most 1 MiB", segs.all { it.length() <= 1024 * 1024 })
    }

    @Test
    fun production_writer_total_cap_deletes_oldest_first() {
        val d = dir("totalcap")
        val writer = FlightWriter(d, boot = 7L, pid = 99, sequenceStore = IncStore(),
            fsync = CountingFsync(), queueCapacity = 64, flushIntervalMs = 10, flushEventCount = 10_000,
            caps = FlightCaps(maxTotalBytes = 2_000_000, maxSegmentAgeMs = Long.MAX_VALUE))
        writer.start()
        val pad = "y".repeat(400_000)
        for (i in 1..8) {
            writer.offer(ev("cap$i", FlightSource.HEARTBEAT, HeartbeatCode.BEAT).copy(f = mapOf("pad" to pad)))
        }
        waitFor { readLines(d).size >= 8 }
        writer.stop()
        val segs = (d.listFiles() ?: emptyArray()).filter { it.name.startsWith("fr-") && it.name.endsWith(".jsonl") }
            .sortedBy { it.name }
        assertTrue("cap enforced: oldest segments deleted", segs.size < 8)
        val total = segs.sumOf { it.length() }
        // deletion is whole-segment: the kept total is the cap plus at most one segment
        assertTrue("total under cap plus one segment", total <= 2_000_000 + 1024 * 1024)
        // oldest-first: the kept segments are the newest by firstSeq, in order
        val firsts = segs.map { it.name.removePrefix("fr-7-").removeSuffix(".jsonl").toLong() }
        assertEquals(firsts.sorted(), firsts)
        val ids = segs.flatMap { it.readLines() }.mapNotNull { Regex("\"id\":\"(cap\\d+)\"").find(it)?.groupValues?.get(1) }
        assertTrue("newest event kept", ids.contains("cap8"))
    }

    @Test
    fun production_writer_age_cap_deletes_oldest_first() {
        val d = dir("agecap")
        val writer = FlightWriter(d, boot = 7L, pid = 99, sequenceStore = IncStore(),
            fsync = CountingFsync(), queueCapacity = 64, flushIntervalMs = 10, flushEventCount = 10_000,
            caps = FlightCaps(maxTotalBytes = Long.MAX_VALUE, maxSegmentAgeMs = 100))
        writer.start()
        val big = "z".repeat(600_000)
        writer.offer(ev("old", FlightSource.HEARTBEAT, HeartbeatCode.BEAT).copy(f = mapOf("pad" to big)))
        waitFor { readLines(d).isNotEmpty() }
        Thread.sleep(300)
        writer.offer(ev("new", FlightSource.HEARTBEAT, HeartbeatCode.BEAT).copy(f = mapOf("pad" to big)))
        waitFor { readLines(d).size >= 2 }
        writer.stop()
        val all = readLines(d)
        assertTrue("newest kept", all.any { it.contains("\"id\":\"new\"") })
        assertFalse("stale oldest deleted", all.any { it.contains("\"id\":\"old\"") })
    }

    /**
     * Spec B.3 edge (audit 139 item 2, reproduced by wall-clock jump / long idle): the ring
     * must never delete the segment the writer still appends to. Age cap expires while the
     * only segment is still open, a flush enforces caps, and the NEXT record must still land
     * in that segment (not in an unlinked inode that vanished from the ring).
     */
    @Test
    fun open_segment_survives_age_cap_flush_wall_clock_jump() {
        val d = dir("openseg")
        val clock = FakeClock(System.currentTimeMillis())
        val writer = FlightWriter(d, boot = 7L, pid = 99, sequenceStore = IncStore(), clock = clock,
            fsync = CountingFsync(), queueCapacity = 64, flushIntervalMs = 10, flushEventCount = 10_000,
            caps = FlightCaps(maxTotalBytes = Long.MAX_VALUE, maxSegmentAgeMs = 100))
        writer.start()
        writer.offer(ev("first", FlightSource.HEARTBEAT, HeartbeatCode.BEAT))
        waitFor { readLines(d).isNotEmpty() }
        // wall-clock jump / long idle: the age cap is long passed while the segment is open
        clock.nowMs += 100_000L
        writer.offer(ev("second", FlightSource.HEARTBEAT, HeartbeatCode.BEAT))
        writer.flush()
        waitFor { readLines(d).size >= 2 }
        writer.stop()
        val segs = (d.listFiles() ?: emptyArray()).filter { it.name.startsWith("fr-") && it.name.endsWith(".jsonl") }
            .sortedBy { it.name }
        assertTrue("open segment kept on disk", segs.isNotEmpty())
        val all = segs.flatMap { it.readLines() }
        assertTrue("first record survived", all.any { it.contains("\"id\":\"first\"") })
        assertTrue("next record survived in the same segment (not an unlinked inode)",
            all.any { it.contains("\"id\":\"second\"") })
        assertEquals("one segment still open and appending", 1, segs.size)
    }

    @Test
    fun a_dying_writer_thread_never_reaches_the_process_crash_handler() {
        val escaped = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val saved = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> escaped.set(e) }
        try {
            val fatal = object : SequenceStore {
                override fun next(): Long = throw OutOfMemoryError("disk or memory gone")
            }
            val w = FlightWriter(dir("dying"), 7L, 99, fatal)
            w.start()
            w.offer(ev("a"))
            w.stop()
            assertEquals(null, escaped.get())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(saved)
        }
    }

    @Test
    fun remembered_ids_are_bounded() {
        val w = FlightWriter(dir("ids"), 7L, 99, IncStore(), fsync = CountingFsync())
        w.start()
        repeat(FlightWriter.MAX_SEQ_IDS + 1) { w.offer(ev("id-$it")) }
        w.stop()
        assertEquals(null, w.seqWrittenFor("id-0"))
        assertEquals(FlightWriter.MAX_SEQ_IDS + 1L, w.seqWrittenFor("id-${FlightWriter.MAX_SEQ_IDS}"))
    }

    @Test
    fun flush_await_is_false_after_a_failed_fsync_even_when_later_fsyncs_succeed() {
        var failing = false
        val w = FlightWriter(dir("fsyncfail"), 7L, 99, IncStore(), fsync = FlightFsync {
            if (failing) throw java.io.IOException("EIO")
        })
        w.start()
        w.offer(ev("ok"))
        assertTrue(w.flushAwait())
        failing = true
        w.offer(ev("exit", FlightSource.PROC, ProcCode.EXIT))
        assertFalse(w.flushAwait())
        failing = false
        assertFalse("the lost fsync is not repaired by a later one", w.flushAwait())
        w.stop()
    }

    @Test
    fun flush_await_is_false_after_a_record_could_not_be_written() {
        var calls = 0L
        val store = object : SequenceStore {
            override fun next(): Long {
                if (++calls == 1L) throw IllegalStateException("store write failed")
                return calls
            }
        }
        val w = FlightWriter(dir("writefail"), 7L, 99, store, fsync = CountingFsync())
        w.start()
        w.offer(ev("lost", FlightSource.PROC, ProcCode.EXIT))
        assertFalse(w.flushAwait())
        w.stop()
    }

    @Test
    fun shutdown_keeps_buffered_records_when_the_drop_record_fails() {
        val d = dir("shutdownfail")
        var failing = false
        val store = object : SequenceStore {
            private var n = 0L
            override fun next(): Long {
                if (failing) throw IllegalStateException("store write failed")
                return ++n
            }
        }
        val w = FlightWriter(d, 7L, 99, store, fsync = CountingFsync(), flushEventCount = 10_000,
            flushIntervalMs = 600_000)
        w.start()
        w.offer(ev("buffered", FlightSource.HEARTBEAT, HeartbeatCode.BEAT))
        waitFor { w.seqWrittenFor("buffered") != null }
        failing = true
        // a drop counted after the last write is only reachable by a race: set it directly
        val field = FlightWriter::class.java.getDeclaredField("pendingDrop").apply { isAccessible = true }
        (field.get(w) as java.util.concurrent.atomic.AtomicLong).set(1L)
        w.stop()
        assertEquals(listOf("buffered"), readLines(d).map { FlightCodec.parse(it).id })
    }

    @Test
    fun drop_count_survives_a_failed_drop_record() {
        val d = dir("dropretry")
        var calls = 0L
        val store = object : SequenceStore {
            override fun next(): Long {
                if (++calls == 1L) throw IllegalStateException("store write failed")
                return calls
            }
        }
        val w = FlightWriter(d, 7L, 99, store, fsync = CountingFsync(), queueCapacity = 1)
        w.offer(ev("first"))
        w.offer(ev("overflow"))
        w.start()
        waitFor { calls >= 1L }
        waitFor { w.offer(ev("later")) }
        w.stop()
        val dropped = readLines(d).map { FlightCodec.parse(it) }.filter { it.code == RecorderCode.DROPPED }
        assertEquals("every drop reported exactly once", w.droppedCount(), dropped.sumOf { it.f["n"] as Long })
    }
}
