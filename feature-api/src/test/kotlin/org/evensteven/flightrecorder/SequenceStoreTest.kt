package org.evensteven.flightrecorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File

/**
 * SequenceStore tests (issue #744 slice 1, spec B.2): strictly increasing,
 * persisted, never reused across instances; corrupt store refuses instead of
 * reusing numbers.
 */
class SequenceStoreTest {

    private fun file(name: String): File {
        val d = File("/var/tmp/opencode/flightrecorder-test", name)
        d.mkdirs()
        d.listFiles()?.forEach { it.delete() }
        return File(d, "seq.txt")
    }

    @Test
    fun strictly_increasing_and_persisted_never_reused_across_instances() {
        val f = file("seq1")
        FileSequenceStore(f).next().let { assertEquals(1L, it) }
        FileSequenceStore(f).next().let { assertEquals(2L, it) }
        val store = FileSequenceStore(f)
        assertEquals(3L, store.next())
        assertEquals(4L, store.next())
        // a brand-new instance on the same file continues, never reuses 1..4
        assertEquals(5L, FileSequenceStore(f).next())
    }

    @Test
    fun write_before_handout_survives_crash_between_write_and_use() {
        val f = file("seq2")
        val store = FileSequenceStore(f)
        val handed = store.next() // 1 persisted before return
        assertEquals(1L, handed)
        f.writeText("1") // simulate crash after persist before use
        assertEquals(2L, FileSequenceStore(f).next())
    }

    @Test
    fun corrupt_store_throws_never_resets() {
        val f = file("seq3")
        f.writeText("garbage")
        assertThrows(IllegalStateException::class.java) { FileSequenceStore(f).next() }
    }

    @Test
    fun empty_store_is_corrupt_not_zero_only_missing_starts_zero() {
        val missing = file("seq5-missing")
        missing.delete()
        assertEquals(1L, FileSequenceStore(missing).next())
        val empty = file("seq5-empty")
        empty.writeText("")
        assertThrows(IllegalStateException::class.java) { FileSequenceStore(empty).next() }
    }

    @Test
    fun fake_store_feeds_writer_strictly_increasing_seqs() {
        val f = file("seq4")
        val d = File("/var/tmp/opencode/flightrecorder-test/seq4dir")
        d.mkdirs()
        d.listFiles()?.forEach { it.delete() }
        val store = object : SequenceStore {
            private var n = 0L
            override fun next(): Long {
                n += 7 // canned jumps, still strictly increasing, never reused
                return n
            }
        }
        val writer = FlightWriter(d, boot = 1L, pid = 2, sequenceStore = store,
            fsync = FlightFsync.real, queueCapacity = 16, flushIntervalMs = 10, flushEventCount = 1)
        writer.start()
        writer.offer(FlightEvent(seq = 0L, wall = "w", mono = 1L, boot = 1L, pid = 2,
            src = FlightSource.HEARTBEAT, code = HeartbeatCode.BEAT, id = "a"))
        writer.offer(FlightEvent(seq = 0L, wall = "w", mono = 1L, boot = 1L, pid = 2,
            src = FlightSource.HEARTBEAT, code = HeartbeatCode.BEAT, id = "b"))
        writer.stop()
        val lines = (d.listFiles() ?: emptyArray()).filter { it.name.endsWith(".jsonl") }
            .flatMap { it.readLines() }
        assertEquals(2, lines.size)
        val seqs = lines.map { FlightCodec.parse(it).seq }
        assertEquals(listOf(7L, 14L), seqs)
    }
}
