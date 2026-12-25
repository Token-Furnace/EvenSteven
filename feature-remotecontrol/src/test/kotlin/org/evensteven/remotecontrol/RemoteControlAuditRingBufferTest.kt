package org.evensteven.remotecontrol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Tests for the remote-control audit ring buffer and the REMOTE CONTROL
 * indicator state machine (issue arch-core #489, Slice B).
 *
 * Pure JVM: JUnit 4 + kotlin stdlib + java.util.concurrent only. The JSON
 * validity assertions are made with a strict RFC 8259 parser written in
 * this file ([StrictJson]) — NO third-party JSON library is used, mirroring
 * the production code's zero-dependency constraint.
 */
class RemoteControlAuditRingBufferTest {

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private fun newBuffer(capacity: Int = RemoteControlAuditRingBuffer.DEFAULT_CAPACITY) =
        RemoteControlAuditRingBuffer(capacity)

    private fun sampleEntryValues(i: Int) = Sample(
        timestampMs = 1_737_000_000_000L + i,
        requestId = "req-$i",
        keyId = "key-$i",
        transport = if (i % 2 == 0) RemoteControlTransport.ADB_LOOPBACK else RemoteControlTransport.TSNET,
        action = "ACTION-$i",
        outcome = RemoteControlAuditOutcome.entries[i % RemoteControlAuditOutcome.entries.size],
        durationMs = i.toLong(),
    )

    private data class Sample(
        val timestampMs: Long,
        val requestId: String,
        val keyId: String,
        val transport: RemoteControlTransport,
        val action: String,
        val outcome: RemoteControlAuditOutcome,
        val durationMs: Long,
    )

    private fun RemoteControlAuditRingBuffer.recordSample(i: Int): RemoteControlAuditEntry {
        val s = sampleEntryValues(i)
        return record(
            timestampMs = s.timestampMs,
            requestId = s.requestId,
            keyId = s.keyId,
            transport = s.transport,
            action = s.action,
            outcome = s.outcome,
            durationMs = s.durationMs,
        )
    }

    @Suppress("FunctionName")
    private fun expectEntry(entry: RemoteControlAuditEntry, sequenceId: Long, s: Sample) {
        assertEquals("sequenceId", sequenceId, entry.sequenceId)
        assertEquals("timestampMs", s.timestampMs, entry.timestampMs)
        assertEquals("requestId", s.requestId, entry.requestId)
        assertEquals("keyId", s.keyId, entry.keyId)
        assertEquals("transport", s.transport, entry.transport)
        assertEquals("action", s.action, entry.action)
        assertEquals("outcome", s.outcome, entry.outcome)
        assertEquals("durationMs", s.durationMs, entry.durationMs)
    }

    // ------------------------------------------------------------------
    // construction / capacity
    // ------------------------------------------------------------------

    @Test
    fun default_capacity_is_256_and_initial_state_is_empty() {
        val buffer = RemoteControlAuditRingBuffer()
        assertEquals(256, buffer.capacity)
        assertEquals(0, buffer.size)
        assertEquals(0L, buffer.totalRecorded)
        assertTrue(buffer.snapshot().isEmpty())
        assertEquals("[]}", buffer.toCanonicalJson().takeLast(3))
    }

    @Test
    fun zero_capacity_is_rejected() {
        val e = assertThrows(IllegalArgumentException::class.java) {
            RemoteControlAuditRingBuffer(0)
        }
        assertTrue(e.message!!.contains("capacity"))
    }

    @Test
    fun negative_capacity_is_rejected() {
        val e = assertThrows(IllegalArgumentException::class.java) {
            RemoteControlAuditRingBuffer(-7)
        }
        assertTrue(e.message!!.contains("capacity"))
    }

    // ------------------------------------------------------------------
    // ring semantics
    // ------------------------------------------------------------------

    @Test
    fun snapshot_is_oldest_to_newest_insertion_order() {
        val buffer = newBuffer()
        // Deliberately DESCENDING timestamps: ring order is insertion order,
        // not timestamp order.
        val first = buffer.recordSample(2) // timestamp 1737000000002
        val second = buffer.recordSample(1) // timestamp 1737000000001
        val third = buffer.recordSample(0) // timestamp 1737000000000
        expectEntry(first, 1, sampleEntryValues(2))
        expectEntry(second, 2, sampleEntryValues(1))
        expectEntry(third, 3, sampleEntryValues(0))
        val snap = buffer.snapshot()
        assertEquals(listOf(1L, 2L, 3L), snap.map { it.sequenceId })
        assertEquals(listOf(1737000000002L, 1737000000001L, 1737000000000L), snap.map { it.timestampMs })
        assertEquals(3, buffer.size)
        assertEquals(3L, buffer.totalRecorded)
    }

    @Test
    fun ring_wraps_and_evicts_oldest_fifo() {
        val buffer = newBuffer(capacity = 3)
        repeat(5) { buffer.recordSample(it) }
        val snap = buffer.snapshot()
        assertEquals(3, snap.size)
        // Entries 1 and 2 were evicted; the ring holds exactly 3, 4, 5 in order.
        assertEquals(listOf(3L, 4L, 5L), snap.map { it.sequenceId })
        assertEquals("ACTION-2", snap[0].action) // sequenceId 3 == index 2
        assertEquals("ACTION-3", snap[1].action)
        assertEquals("ACTION-4", snap[2].action)
        assertEquals(5L, buffer.totalRecorded)
    }

    @Test
    fun steady_state_keeps_exactly_capacity_entries() {
        val buffer = newBuffer(capacity = 4)
        repeat(6) { buffer.recordSample(it) }
        assertEquals(listOf(3L, 4L, 5L, 6L), buffer.snapshot().map { it.sequenceId })
        assertEquals(4, buffer.size)
    }

    @Test
    fun sequence_ids_are_monotonic_and_unique() {
        val buffer = newBuffer()
        repeat(100) { i ->
            val entry = buffer.recordSample(i)
            assertEquals((i + 1).toLong(), entry.sequenceId)
        }
        val snap = buffer.snapshot()
        assertEquals((1L..100L).toList(), snap.map { it.sequenceId })
        // strictly increasing
        assertTrue(snap.zipWithNext().all { (a, b) -> a.sequenceId < b.sequenceId })
        assertEquals(100L, buffer.totalRecorded)
    }

    @Test
    fun counts_by_outcome_are_cumulative_across_eviction() {
        val buffer = newBuffer(capacity = 2)
        buffer.record(1L, "r1", "k", RemoteControlTransport.ADB_LOOPBACK, "A", RemoteControlAuditOutcome.ACCEPTED, 1L)
        buffer.record(2L, "r2", "k", RemoteControlTransport.TSNET, "B", RemoteControlAuditOutcome.REJECTED_SIGNATURE, 2L)
        buffer.record(3L, "r3", "k", RemoteControlTransport.ADB_LOOPBACK, "C", RemoteControlAuditOutcome.ACCEPTED, 3L)
        // The ring only holds the last two entries, but the counters must
        // still reflect ALL THREE recorded entries (eviction never rewinds).
        val counts = buffer.countsByOutcome()
        assertEquals(2L, counts[RemoteControlAuditOutcome.ACCEPTED])
        assertEquals(1L, counts[RemoteControlAuditOutcome.REJECTED_SIGNATURE])
        assertEquals(3L, counts.values.sum())
        assertEquals(3L, buffer.totalRecorded)
        assertEquals(2, buffer.snapshot().size)
    }

    @Test
    fun counts_by_outcome_lists_every_outcome_in_enum_order() {
        val buffer = newBuffer()
        buffer.record(1L, "r1", "k", RemoteControlTransport.ADB_LOOPBACK, "A", RemoteControlAuditOutcome.ACCEPTED, 1L)
        val counts = buffer.countsByOutcome()
        assertEquals(RemoteControlAuditOutcome.entries.toList(), counts.keys.toList())
        assertEquals(
            listOf(1L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L),
            RemoteControlAuditOutcome.entries.map { counts[it] },
        )
        assertEquals(RemoteControlAuditOutcome.entries.size, counts.size)
    }

    @Test
    fun counts_by_outcome_is_an_immutable_snapshot() {
        val buffer = newBuffer()
        buffer.record(1L, "r1", "k", RemoteControlTransport.ADB_LOOPBACK, "A", RemoteControlAuditOutcome.ACCEPTED, 1L)
        val counts = buffer.countsByOutcome()
        val mutable = counts as MutableMap<RemoteControlAuditOutcome, Long>
        assertThrows(UnsupportedOperationException::class.java) {
            mutable[RemoteControlAuditOutcome.ACCEPTED] = 99L
        }
        // Local mutation of a second snapshot must not leak either.
        val countsAgain = buffer.countsByOutcome()
        assertEquals(1L, countsAgain[RemoteControlAuditOutcome.ACCEPTED])
        assertEquals(1L, buffer.countsByOutcome()[RemoteControlAuditOutcome.ACCEPTED])
    }

    @Test
    fun snapshot_is_a_defensive_copy() {
        val buffer = newBuffer()
        buffer.recordSample(0)
        val snap = buffer.snapshot()
        // The returned list is immutable.
        assertThrows(UnsupportedOperationException::class.java) {
            (snap as MutableList<RemoteControlAuditEntry>).add(snap[0])
        }
        // And it does not alias the ring's internal storage: recording more
        // entries never mutates an earlier snapshot.
        buffer.recordSample(1)
        buffer.recordSample(2)
        assertEquals(1, snap.size)
        assertEquals(1L, snap.single().sequenceId)
        assertEquals(3, buffer.snapshot().size)
        assertEquals(3L, buffer.snapshot().last().sequenceId)
    }

    @Test
    fun clear_empties_ring_and_resets_counts_without_reusing_ids() {
        val buffer = newBuffer()
        repeat(3) { buffer.recordSample(it) }
        buffer.clear()
        assertEquals(0, buffer.size)
        assertEquals(0L, buffer.totalRecorded)
        assertTrue(buffer.snapshot().isEmpty())
        assertTrue(buffer.countsByOutcome().values.all { it == 0L })
        // Sequence ids are never reused, even after clear(): the next
        // recorded entry continues the monotonic counter at 4.
        val next = buffer.recordSample(9)
        assertEquals(4L, next.sequenceId)
        assertEquals(1, buffer.size)
        assertEquals(1L, buffer.totalRecorded)
    }

    // ------------------------------------------------------------------
    // JSON export
    // ------------------------------------------------------------------

    @Test
    fun canonical_json_exact_shape_for_single_entry() {
        val buffer = newBuffer() // default capacity 256
        buffer.record(
            timestampMs = 1_737_000_000_000L,
            requestId = "req-1",
            keyId = "key-A",
            transport = RemoteControlTransport.ADB_LOOPBACK,
            action = "DIAL",
            outcome = RemoteControlAuditOutcome.ACCEPTED,
            durationMs = 12L,
        )
        val expected =
            "{\"schemaVersion\":1,\"capacity\":256,\"totalRecorded\":1,\"entries\":[" +
                "{\"sequenceId\":1,\"timestampMs\":1737000000000,\"requestId\":\"req-1\"," +
                "\"keyId\":\"key-A\",\"transport\":\"ADB_LOOPBACK\",\"action\":\"DIAL\"," +
                "\"outcome\":\"ACCEPTED\",\"durationMs\":12}]}"
        assertEquals(expected, buffer.toCanonicalJson())
    }

    @Test
    fun empty_buffer_json_has_empty_entries_array() {
        val json = newBuffer().toCanonicalJson()
        assertEquals("{\"schemaVersion\":1,\"capacity\":256,\"totalRecorded\":0,\"entries\":[]}", json)
        StrictJson.parse(json) // must still be valid RFC 8259
    }

    @Test
    fun json_escapes_quotes_backslashes_and_control_chars() {
        val buffer = newBuffer()
        val hostile = "a\"b\\c\nd\te\u0000z\u0001y\u001fw/x\u007Fv"
        buffer.record(
            timestampMs = 1L,
            requestId = hostile,
            keyId = "k",
            transport = RemoteControlTransport.TSNET,
            action = "a",
            outcome = RemoteControlAuditOutcome.REJECTED_MALFORMED,
            durationMs = 0L,
        )
        val json = buffer.toCanonicalJson()
        // Quotes, backslashes and control characters are escaped; the
        // solidus `/` is NOT escaped; DEL (U+007F) is NOT a control char
        // per RFC 8259 and stays raw.
        val expectedFragment = "a\\\"b\\\\c\\nd\\te\\u0000z\\u0001y\\u001fw/x\u007Fv"
        assertTrue("missing escaped fragment: $json", json.contains(expectedFragment))
        assertFalse("DEL must not be escaped: $json", json.contains("\\u007f"))
        assertFalse("solidus must not be escaped: $json", json.contains("\\/"))
    }

    @Test
    fun json_is_strictly_valid_and_round_trips_hostile_strings() {
        val buffer = newBuffer()
        val hostile = "q\"b\\c\nd\re\u0002f\u001Eb\u0000s\u007Fd"
        buffer.record(1L, hostile, "k\u00e9", RemoteControlTransport.ADB_LOOPBACK, "act", RemoteControlAuditOutcome.DUPLICATE_IDEMPOTENT, 5L)
        val json = buffer.toCanonicalJson()
        // 1) No raw control character anywhere in the document.
        assertTrue("raw control byte in output", json.none { it.code < 0x20 })
        // 2) The document parses under a strict RFC 8259 grammar.
        val parsed = StrictJson.parse(json) as Map<*, *>
        assertEquals(1L, parsed["schemaVersion"])
        val entry = (parsed["entries"] as List<*>).single() as Map<*, *>
        // 3) Round trip: decoded strings are byte-identical to the inputs.
        assertEquals(hostile, entry["requestId"])
        assertEquals("k\u00e9", entry["keyId"])
        assertEquals(1L, entry["sequenceId"])
        assertEquals("DUPLICATE_IDEMPOTENT", entry["outcome"])
        assertEquals("ADB_LOOPBACK", entry["transport"])
    }

    @Test
    fun json_round_trips_all_outcomes_transports_and_unicode() {
        val buffer = newBuffer(capacity = 32)
        val outcomes = RemoteControlAuditOutcome.entries
        val transports = RemoteControlTransport.entries
        outcomes.forEachIndexed { i, outcome ->
            buffer.record(
                timestampMs = i.toLong(),
                requestId = "req-😀-远程-$i",
                keyId = "key $i ✓",
                transport = transports[i % transports.size],
                action = "ACT-$i",
                outcome = outcome,
                durationMs = (i * 7).toLong(),
            )
        }
        val json = buffer.toCanonicalJson()
        val parsed = StrictJson.parse(json) as Map<*, *>
        val entries = parsed["entries"] as List<*>
        assertEquals(outcomes.size, entries.size)
        assertEquals(
            setOf("ADB_LOOPBACK", "TSNET"),
            entries.map { (it as Map<*, *>)["transport"] }.toSet(),
        )
        assertEquals(outcomes.map { it.name }, entries.map { (it as Map<*, *>)["outcome"] })
        outcomes.forEachIndexed { i, _ ->
            val entry = entries[i] as Map<*, *>
            assertEquals((i + 1).toLong(), entry["sequenceId"])
            assertEquals("req-😀-远程-$i", entry["requestId"])
            assertEquals("key $i ✓", entry["keyId"])
            assertEquals(i.toLong(), entry["timestampMs"])
            assertEquals((i * 7).toLong(), entry["durationMs"])
        }
        // The raw (paired) emoji survives as real UTF-8, not escapes.
        assertTrue(json.contains("😀"))
        assertTrue(json.contains("远程"))
    }

    @Test
    fun json_escapes_lone_surrogates_and_keeps_paired_emoji_raw() {
        val buffer = newBuffer()
        val lone = "ok\uD83D" // lone high surrogate U+D83D
        buffer.record(1L, lone, "k", RemoteControlTransport.ADB_LOOPBACK, "a", RemoteControlAuditOutcome.ACCEPTED, 0L)
        val json = buffer.toCanonicalJson()
        // The lone surrogate is escaped (lowercase hex), never emitted raw.
        assertTrue(json.contains("\\ud83d"))
        assertTrue("lone surrogate must not appear raw", json.none { it.isSurrogate() })
        val entry = ((StrictJson.parse(json) as Map<*, *>)["entries"] as List<*>).single() as Map<*, *>
        assertEquals(lone, entry["requestId"])

        // A properly paired surrogate (real emoji) is NOT escaped.
        val emoji = "\uD83D\uDE00-ok" // paired surrogate U+1F600
        val buffer2 = newBuffer()
        buffer2.record(1L, emoji, "k", RemoteControlTransport.TSNET, "a", RemoteControlAuditOutcome.ACCEPTED, 0L)
        val json2 = buffer2.toCanonicalJson()
        assertTrue("emoji should stay raw", json2.contains(emoji))
        assertFalse(json2.contains("\\ud83d\\ude00"))
    }

    @Test
    fun json_is_deterministic_across_calls_and_identical_buffers() {
        fun buildFilled(): RemoteControlAuditRingBuffer {
            val buffer = newBuffer(capacity = 3)
            repeat(5) { buffer.recordSample(it) }
            return buffer
        }
        val a = buildFilled()
        val b = buildFilled()
        assertEquals(a.toCanonicalJson(), a.toCanonicalJson())
        assertEquals(a.toCanonicalJson(), b.toCanonicalJson())
    }

    @Test
    fun json_reflects_wrap_and_current_capacity() {
        val buffer = newBuffer(capacity = 2)
        repeat(4) { buffer.recordSample(it) }
        val parsed = StrictJson.parse(buffer.toCanonicalJson()) as Map<*, *>
        assertEquals(2L, parsed["capacity"])
        assertEquals(4L, parsed["totalRecorded"])
        val entries = parsed["entries"] as List<*>
        assertEquals(2, entries.size)
        assertEquals(3L, (entries[0] as Map<*, *>)["sequenceId"])
        assertEquals(4L, (entries[1] as Map<*, *>)["sequenceId"])
    }

    // ------------------------------------------------------------------
    // concurrency
    // ------------------------------------------------------------------

    @Test
    fun concurrent_recording_yields_full_permutation_of_ids() {
        val buffer = newBuffer(capacity = 256)
        val threadsCount = 8
        val perThread = 125
        val total = threadsCount * perThread // 1000
        val collected = ConcurrentLinkedQueue<Long>()
        val failure = AtomicReference<Throwable>()
        // Single "GO" signal released after all workers have started.
        val start = CountDownLatch(1)

        val workers = (0 until threadsCount).map { t ->
            Thread {
                try {
                    start.await()
                    for (i in 0 until perThread) {
                        val entry = buffer.recordSample(t * perThread + i)
                        collected.add(entry.sequenceId)
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }
        }
        workers.forEach { it.start() }
        start.countDown()
        workers.forEach {
            it.join(15_000)
            assertFalse("worker thread did not finish", it.isAlive)
        }
        assertNull(failure.get())

        assertEquals(total.toLong(), buffer.totalRecorded)
        val ids = collected.toList()
        assertEquals(total, ids.size)
        assertEquals("sequence ids must be unique", total, ids.toSet().size)
        assertEquals("ids must be exactly 1..1000 in some order", (1L..total.toLong()).sum(), ids.sum())
        // FIFO wrap: the ring holds the LAST 256 globally recorded ids,
        // strictly increasing.
        val snapIds = buffer.snapshot().map { it.sequenceId }
        assertEquals((745L..1000L).toList(), snapIds)
        assertTrue(snapIds.zipWithNext().all { (a, b) -> a < b })
        // Cumulative counters still sum to every recorded entry.
        assertEquals(total.toLong(), buffer.countsByOutcome().values.sum())
        val parsed = StrictJson.parse(buffer.toCanonicalJson()) as Map<*, *>
        assertEquals(1000L, parsed["totalRecorded"])
        assertEquals(256L, parsed["capacity"])
        assertEquals(256, (parsed["entries"] as List<*>).size)
    }

    @Test
    fun concurrent_readers_and_writers_stay_consistent() {
        val buffer = newBuffer(capacity = 32)
        val failure = AtomicReference<Throwable>()
        val start = CountDownLatch(1)
        val stop = AtomicBoolean(false)
        val writersPerThread = 50
        val writerCount = 4
        val readerCount = 4

        val readers = (0 until readerCount).map {
            Thread {
                try {
                    start.await()
                    while (!stop.get()) {
                        StrictJson.parse(buffer.toCanonicalJson()) // must always be valid
                        val counts = buffer.countsByOutcome()
                        assertEquals(RemoteControlAuditOutcome.entries.size, counts.size)
                        assertTrue(buffer.snapshot().size <= buffer.capacity)
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }
        }
        val writers = (0 until writerCount).map { t ->
            Thread {
                try {
                    start.await()
                    for (i in 0 until writersPerThread) buffer.recordSample(t * writersPerThread + i)
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }
        }
        (readers + writers).forEach { it.start() }
        start.countDown()
        writers.forEach { it.join(15_000) }
        stop.set(true)
        (readers + writers).forEach {
            it.join(15_000)
            assertFalse("thread did not finish", it.isAlive)
        }
        assertNull(failure.get())

        assertEquals((writerCount * writersPerThread).toLong(), buffer.totalRecorded)
        assertEquals(32, buffer.snapshot().size)
        assertEquals((writerCount * writersPerThread).toLong(), buffer.countsByOutcome().values.sum())
        val parsed = StrictJson.parse(buffer.toCanonicalJson()) as Map<*, *>
        assertEquals(200L, parsed["totalRecorded"])
    }

    // ------------------------------------------------------------------
    // privacy guard: no sensitive content fields
    // ------------------------------------------------------------------

    @Test
    fun entry_carries_no_sensitive_content_fields() {
        val fieldNames = RemoteControlAuditEntry::class.java.declaredFields.map { it.name }.toSet()
        assertEquals(
            "RemoteControlAuditEntry must have exactly the 8 metadata fields",
            setOf(
                "sequenceId", "timestampMs", "requestId", "keyId",
                "transport", "action", "outcome", "durationMs",
            ),
            fieldNames,
        )
        val forbidden = listOf(
            "payload", "message", "contact", "targetNumber", "target",
            "number", "body", "text", "recipient", "phone", "content",
        )
        val leaked = forbidden.filter { f -> fieldNames.any { it.equals(f, ignoreCase = true) } }
        assertTrue("forbidden sensitive-ish fields present: $leaked", leaked.isEmpty())
    }

    // ------------------------------------------------------------------
    // indicator state machine
    // ------------------------------------------------------------------

    @Test
    fun indicator_state_is_off_by_default_and_never_required_when_disabled() {
        val initial = RemoteControlSessionIndicatorState.INITIAL
        assertFalse(initial.isEnabled)
        assertFalse(initial.indicatorRequired)
        assertEquals(0, initial.activeSessionCount)
        assertTrue(initial.activeTransports.isEmpty())
        assertNull(initial.lastRequestMs)
        assertTrue(initial.sessionsByTransport.isEmpty())

        // Disabled is a no-op from the initial state and stays off.
        val afterDisable = RemoteControlIndicatorReducer.reduce(initial, RemoteControlIndicatorEvent.Disabled)
        assertEquals(initial, afterDisable)
        assertFalse(afterDisable.indicatorRequired)

        // Even activity while DISABLED (e.g. a rejected request observed)
        // must NOT light up the indicator: off-by-default.
        val observedWhileDisabled = RemoteControlIndicatorReducer.reduce(
            initial,
            RemoteControlIndicatorEvent.RequestObserved(42L),
        )
        assertFalse(observedWhileDisabled.isEnabled)
        assertFalse(observedWhileDisabled.indicatorRequired)
        assertEquals(42L, observedWhileDisabled.lastRequestMs)
    }

    @Test
    fun indicator_required_with_zero_sessions_when_enabled() {
        var state = RemoteControlIndicatorReducer.reduce(
            RemoteControlSessionIndicatorState.INITIAL,
            RemoteControlIndicatorEvent.Enabled,
        )
        assertTrue(state.isEnabled)
        // THE invariant: enabled means the non-dismissable REMOTE CONTROL
        // indicator is required, even with NO active sessions, NO active
        // transports and NO request ever observed.
        assertTrue(state.indicatorRequired)
        assertEquals(0, state.activeSessionCount)
        assertTrue(state.activeTransports.isEmpty())
        assertNull(state.lastRequestMs)

        // The invariant also survives an idempotent re-enable.
        state = RemoteControlIndicatorReducer.reduce(state, RemoteControlIndicatorEvent.Enabled)
        assertTrue(state.isEnabled)
        assertTrue(state.indicatorRequired)
    }

    @Test
    fun reducer_tracks_sessions_per_transport_consistently() {
        var s = RemoteControlIndicatorReducer.reduce(
            RemoteControlSessionIndicatorState.INITIAL,
            RemoteControlIndicatorEvent.Enabled,
        )
        s = RemoteControlIndicatorReducer.reduce(s, RemoteControlIndicatorEvent.SessionOpened(RemoteControlTransport.ADB_LOOPBACK))
        s = RemoteControlIndicatorReducer.reduce(s, RemoteControlIndicatorEvent.SessionOpened(RemoteControlTransport.ADB_LOOPBACK))
        s = RemoteControlIndicatorReducer.reduce(s, RemoteControlIndicatorEvent.SessionOpened(RemoteControlTransport.TSNET))
        assertEquals(3, s.activeSessionCount)
        assertEquals(setOf(RemoteControlTransport.ADB_LOOPBACK, RemoteControlTransport.TSNET), s.activeTransports)
        assertEquals(mapOf(RemoteControlTransport.ADB_LOOPBACK to 2, RemoteControlTransport.TSNET to 1), s.sessionsByTransport)

        // One of two ADB sessions closes: ADB stays active.
        s = RemoteControlIndicatorReducer.reduce(s, RemoteControlIndicatorEvent.SessionClosed(RemoteControlTransport.ADB_LOOPBACK))
        assertEquals(2, s.activeSessionCount)
        assertEquals(setOf(RemoteControlTransport.ADB_LOOPBACK, RemoteControlTransport.TSNET), s.activeTransports)

        // Last ADB session closes: only TSNET remains.
        s = RemoteControlIndicatorReducer.reduce(s, RemoteControlIndicatorEvent.SessionClosed(RemoteControlTransport.ADB_LOOPBACK))
        assertEquals(1, s.activeSessionCount)
        assertEquals(setOf(RemoteControlTransport.TSNET), s.activeTransports)
        assertTrue(s.indicatorRequired) // enabled with 1 session -> indicator required

        // Last TSNET session closes: count 0, but the indicator is STILL
        // required because the feature is enabled (non-dismissable).
        s = RemoteControlIndicatorReducer.reduce(s, RemoteControlIndicatorEvent.SessionClosed(RemoteControlTransport.TSNET))
        assertEquals(0, s.activeSessionCount)
        assertTrue(s.activeTransports.isEmpty())
        assertTrue(s.sessionsByTransport.isEmpty())
        assertTrue(s.indicatorRequired)
    }

    @Test
    fun session_close_never_drives_the_count_negative() {
        var s = RemoteControlIndicatorReducer.reduce(
            RemoteControlSessionIndicatorState.INITIAL,
            RemoteControlIndicatorEvent.SessionClosed(RemoteControlTransport.TSNET),
        )
        assertEquals(0, s.activeSessionCount)
        assertTrue(s.activeTransports.isEmpty())

        s = RemoteControlIndicatorReducer.reduce(s, RemoteControlIndicatorEvent.Enabled)
        s = RemoteControlIndicatorReducer.reduce(s, RemoteControlIndicatorEvent.SessionOpened(RemoteControlTransport.ADB_LOOPBACK))
        s = RemoteControlIndicatorReducer.reduce(s, RemoteControlIndicatorEvent.SessionClosed(RemoteControlTransport.ADB_LOOPBACK))
        s = RemoteControlIndicatorReducer.reduce(s, RemoteControlIndicatorEvent.SessionClosed(RemoteControlTransport.ADB_LOOPBACK))
        assertEquals(0, s.activeSessionCount)
        assertTrue(s.activeTransports.isEmpty())
        assertTrue(s.sessionsByTransport.isEmpty())
        assertTrue(s.indicatorRequired)
    }

    @Test
    fun indicator_required_true_through_transport_changes() {
        var s = RemoteControlSessionIndicatorState.INITIAL
        val steps = listOf<RemoteControlIndicatorEvent>(
            RemoteControlIndicatorEvent.Enabled,
            RemoteControlIndicatorEvent.SessionOpened(RemoteControlTransport.TSNET),
            RemoteControlIndicatorEvent.SessionClosed(RemoteControlTransport.TSNET),
            RemoteControlIndicatorEvent.SessionOpened(RemoteControlTransport.ADB_LOOPBACK),
            RemoteControlIndicatorEvent.SessionOpened(RemoteControlTransport.TSNET),
            RemoteControlIndicatorEvent.SessionClosed(RemoteControlTransport.ADB_LOOPBACK),
            RemoteControlIndicatorEvent.SessionClosed(RemoteControlTransport.TSNET),
            RemoteControlIndicatorEvent.SessionOpened(RemoteControlTransport.ADB_LOOPBACK),
        )
        val requiredPerStep = mutableListOf<Boolean>()
        for (event in steps) {
            s = RemoteControlIndicatorReducer.reduce(s, event)
            requiredPerStep.add(s.indicatorRequired)
        }
        // After the Enabled event, indicatorRequired is true at EVERY step,
        // across zero sessions, transport opens and transport closes.
        assertEquals(List(steps.size) { true }, requiredPerStep)
        assertTrue(s.isEnabled)
        assertEquals(1, s.activeSessionCount)
        assertEquals(setOf(RemoteControlTransport.ADB_LOOPBACK), s.activeTransports)
    }

    @Test
    fun disable_resets_everything_and_clears_the_indicator() {
        var s = RemoteControlIndicatorReducer.reduce(
            RemoteControlSessionIndicatorState.INITIAL,
            RemoteControlIndicatorEvent.Enabled,
        )
        s = RemoteControlIndicatorReducer.reduce(s, RemoteControlIndicatorEvent.SessionOpened(RemoteControlTransport.TSNET))
        s = RemoteControlIndicatorReducer.reduce(s, RemoteControlIndicatorEvent.RequestObserved(777L))
        assertTrue(s.indicatorRequired)

        s = RemoteControlIndicatorReducer.reduce(s, RemoteControlIndicatorEvent.Disabled)
        assertFalse(s.isEnabled)
        assertFalse(s.indicatorRequired)
        assertEquals(0, s.activeSessionCount)
        assertTrue(s.activeTransports.isEmpty())
        assertNull(s.lastRequestMs)
        assertTrue(s.sessionsByTransport.isEmpty())
        assertEquals(RemoteControlSessionIndicatorState.INITIAL, s)
    }

    @Test
    fun request_observed_sets_last_request_ms_last_write_wins() {
        var s = RemoteControlIndicatorReducer.reduce(
            RemoteControlSessionIndicatorState.INITIAL,
            RemoteControlIndicatorEvent.RequestObserved(1_727_000_000L),
        )
        assertEquals(1_727_000_000L, s.lastRequestMs)
        s = RemoteControlIndicatorReducer.reduce(s, RemoteControlIndicatorEvent.RequestObserved(9_999_999L))
        assertEquals(9_999_999L, s.lastRequestMs)
        // Observing requests does not silently enable the feature.
        assertFalse(s.isEnabled)
        assertFalse(s.indicatorRequired)
    }

    @Test
    fun indicator_invariant_is_exhaustive_over_the_field_space() {
        val enabledOptions = listOf(false, true)
        val counts = listOf(0, 3)
        val transportSets = listOf(
            emptySet<RemoteControlTransport>(),
            setOf(RemoteControlTransport.ADB_LOOPBACK),
            setOf(RemoteControlTransport.TSNET),
            setOf(RemoteControlTransport.ADB_LOOPBACK, RemoteControlTransport.TSNET),
        )
        val lastRequests = listOf<Long?>(null, 1_727L)
        var combinations = 0
        for (enabled in enabledOptions) {
            for (count in counts) {
                for (transports in transportSets) {
                    for (last in lastRequests) {
                        val state = RemoteControlSessionIndicatorState(
                            isEnabled = enabled,
                            activeSessionCount = count,
                            activeTransports = transports,
                            lastRequestMs = last,
                            sessionsByTransport = transports.associateWith { 1 },
                        )
                        // THE invariant: indicatorRequired == isEnabled,
                        // for EVERY combination of the other fields.
                        assertEquals(
                            "indicatorRequired must equal isEnabled (enabled=$enabled, count=$count, transports=$transports, last=$last)",
                            enabled,
                            state.indicatorRequired,
                        )
                        combinations++
                    }
                }
            }
        }
        assertEquals(2 * 2 * 4 * 2, combinations)
    }

    // ------------------------------------------------------------------
    // enums: transport coverage
    // ------------------------------------------------------------------

    @Test
    fun transports_are_exactly_adb_loopback_and_tsnet() {
        assertEquals(listOf("ADB_LOOPBACK", "TSNET"), RemoteControlTransport.entries.map { it.name })
        assertEquals(2, RemoteControlTransport.entries.size)
    }

    @Test
    fun outcomes_are_exactly_the_ten_pipeline_classifications() {
        assertEquals(
            listOf(
                "ACCEPTED",
                "DUPLICATE_IDEMPOTENT",
                "REJECTED_DISABLED",
                "REJECTED_SIGNATURE",
                "REJECTED_SKEW",
                "REJECTED_REPLAY",
                "REJECTED_CONFLICT",
                "REJECTED_EMERGENCY",
                "REJECTED_MALFORMED",
                // #854 fail-closed corrupt-store refusal added last.
                "REJECTED_STORE_UNAVAILABLE",
            ),
            RemoteControlAuditOutcome.entries.map { it.name },
        )
        assertEquals(10, RemoteControlAuditOutcome.entries.size)
    }

    // ------------------------------------------------------------------
    // strict RFC 8259 validator used by the JSON tests (no third-party deps)
    // ------------------------------------------------------------------

    /**
     * Minimal strict RFC 8259 (JSON) parser/validator. Deliberately
     * hand-written so the test module has ZERO third-party JSON
     * dependencies. Accepts the full JSON grammar (objects, arrays,
     * strings, numbers, true/false/null) and REJECTS:
     * raw control characters inside strings, unknown escapes, malformed
     * `\uXXXX`, leading zeros in numbers, trailing content, and empty
     * input. `\uXXXX` hex digits are accepted in either case.
     */
    private object StrictJson {

        fun parse(text: String): Any? {
            val p = Parser(text)
            val value = p.parseValue()
            p.skipWhitespace()
            if (!p.atEnd()) p.fail("trailing content")
            return value
        }

        private class Parser(private val text: String) {
            private var pos = 0

            fun atEnd() = pos >= text.length

            fun fail(message: String): Nothing =
                throw IllegalArgumentException("invalid JSON: $message (offset $pos)")

            fun skipWhitespace() {
                while (!atEnd() && text[pos] in WS) pos++
            }

            private fun peek(): Char {
                if (atEnd()) fail("unexpected end of input")
                return text[pos]
            }

            private fun expect(c: Char) {
                if (atEnd() || text[pos] != c) fail("expected '$c'")
                pos++
            }

            fun parseValue(): Any? {
                skipWhitespace()
                return when (peek()) {
                    '{' -> parseObject()
                    '[' -> parseArray()
                    '"' -> parseString()
                    't' -> parseLiteral("true", true)
                    'f' -> parseLiteral("false", false)
                    'n' -> parseLiteral("null", null)
                    else -> parseNumber()
                }
            }

            private fun parseObject(): Map<String, Any?> {
                expect('{')
                val map = LinkedHashMap<String, Any?>()
                skipWhitespace()
                if (peek() == '}') {
                    pos++
                    return map
                }
                while (true) {
                    skipWhitespace()
                    if (peek() != '"') fail("expected object key string")
                    val key = parseString()
                    skipWhitespace()
                    expect(':')
                    map[key] = parseValue()
                    skipWhitespace()
                    when (peek()) {
                        ',' -> pos++
                        '}' -> {
                            pos++
                            return map
                        }
                        else -> fail("expected ',' or '}' in object")
                    }
                }
            }

            private fun parseArray(): List<Any?> {
                expect('[')
                val list = ArrayList<Any?>()
                skipWhitespace()
                if (peek() == ']') {
                    pos++
                    return list
                }
                while (true) {
                    list.add(parseValue())
                    skipWhitespace()
                    when (peek()) {
                        ',' -> pos++
                        ']' -> {
                            pos++
                            return list
                        }
                        else -> fail("expected ',' or ']' in array")
                    }
                }
            }

            private fun parseString(): String {
                expect('"')
                val sb = StringBuilder()
                while (true) {
                    if (atEnd()) fail("unterminated string")
                    val c = text[pos]
                    when {
                        c == '"' -> {
                            pos++
                            return sb.toString()
                        }
                        c == '\\' -> {
                            pos++
                            if (atEnd()) fail("unterminated escape")
                            when (val e = text[pos]) {
                                '"' -> {
                                    sb.append('"')
                                    pos++
                                }
                                '\\' -> {
                                    sb.append('\\')
                                    pos++
                                }
                                '/' -> {
                                    sb.append('/')
                                    pos++
                                }
                                'b' -> {
                                    sb.append('\b')
                                    pos++
                                }
                                'f' -> {
                                    sb.append('\u000C')
                                    pos++
                                }
                                'n' -> {
                                    sb.append('\n')
                                    pos++
                                }
                                'r' -> {
                                    sb.append('\r')
                                    pos++
                                }
                                't' -> {
                                    sb.append('\t')
                                    pos++
                                }
                                'u' -> sb.append(parseUnicodeEscape())
                                else -> fail("invalid escape '$e'")
                            }
                        }
                        c.code < 0x20 -> fail("raw control character in string")
                        else -> {
                            sb.append(c)
                            pos++
                        }
                    }
                }
            }

            private fun parseUnicodeEscape(): Char {
                // Called with pos pointing AT 'u'; consumes 'u' + 4 hex digits.
                if (pos + 5 > text.length) fail("truncated \\uXXXX escape")
                pos++ // consume 'u'
                var code = 0
                repeat(4) {
                    val d = text[pos].hexValue()
                    if (d < 0) fail("invalid hex digit in \\uXXXX")
                    code = code * 16 + d
                    pos++
                }
                return code.toChar()
            }

            private fun parseLiteral(word: String, value: Any?): Any? {
                if (pos + word.length > text.length || text.substring(pos, pos + word.length) != word) {
                    fail("invalid literal")
                }
                pos += word.length
                return value
            }

            private fun parseNumber(): Any {
                val start = pos
                if (peek() == '-') pos++
                if (atEnd() || text[pos] !in DIGITS) fail("expected digit in number")
                if (text[pos] == '0') {
                    pos++
                    if (!atEnd() && text[pos] in DIGITS) fail("leading zero in number")
                } else {
                    while (!atEnd() && text[pos] in DIGITS) pos++
                }
                var isReal = false
                if (!atEnd() && text[pos] == '.') {
                    isReal = true
                    pos++
                    if (atEnd() || text[pos] !in DIGITS) fail("expected digit after '.'")
                    while (!atEnd() && text[pos] in DIGITS) pos++
                }
                if (!atEnd() && (text[pos] == 'e' || text[pos] == 'E')) {
                    isReal = true
                    pos++
                    if (!atEnd() && (text[pos] == '+' || text[pos] == '-')) pos++
                    if (atEnd() || text[pos] !in DIGITS) fail("expected digit in exponent")
                    while (!atEnd() && text[pos] in DIGITS) pos++
                }
                val token = text.substring(start, pos)
                return if (isReal) {
                    token.toDoubleOrNull() ?: fail("malformed number")
                } else {
                    token.toLongOrNull() ?: fail("integer out of range")
                }
            }

            private companion object {
                val WS = charArrayOf(' ', '\t', '\n', '\r')
                val DIGITS = charArrayOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9')
            }
        }
    }
}

/** Hex digit value for a [Char]; -1 if not a hex digit (either case). */
private fun Char.hexValue(): Int = when (this) {
    in '0'..'9' -> code - '0'.code
    in 'a'..'f' -> code - 'a'.code + 10
    in 'A'..'F' -> code - 'A'.code + 10
    else -> -1
}
