/*
 * #851 seat C - authored by a Furnace seat against the frozen API spec, then
 * reviewed and integrated by the sip-core lead. It runs in
 * :eventlog:testDebugUnitTest together with EventLogPureLogicTest.
 *
 * JUnit 4 tests written against the exact production signatures in
 * org.evensteven.phone.eventlog. They cover the Android-free logic only: the
 * Room/SQLCipher round trip, Keystore and writer-thread behaviour need an
 * Android runtime and are OWED as instrumentation (see FINDINGS / PR body).
 */

package org.evensteven.phone.eventlog

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class EventLogPureLogicSeatTest {

    // ------------------------------------------------------------------
    // EventLogLimits
    // ------------------------------------------------------------------

    @Test
    fun limits_matchSpecExactValues() {
        assertEquals(2_592_000_000L, EventLogLimits.MAX_AGE_MS)
        assertEquals(20_971_520L, EventLogLimits.MAX_TOTAL_BYTES)
        assertEquals(500, EventLogLimits.PRUNE_BATCH)
        assertEquals(256, EventLogLimits.WRITE_QUEUE_CAPACITY)
        assertEquals(120, EventLogLimits.REASON_PHRASE_MAX_CHARS)
        assertEquals(120, EventLogLimits.DETAIL_MAX_CHARS)
    }

    // ------------------------------------------------------------------
    // Masking.maskNumber
    // ------------------------------------------------------------------

    @Test
    fun maskNumber_plainDigits_keepsLast3Visible() {
        assertEquals("*******567", Masking.maskNumber("5551234567"))
        assertEquals("*234", Masking.maskNumber("1234"))
    }

    @Test
    fun maskNumber_fewerThanFourDigits_unchanged() {
        assertEquals("12", Masking.maskNumber("12"))
        assertEquals("123", Masking.maskNumber("123"))
        assertEquals("+12", Masking.maskNumber("+12"))
        assertEquals("", Masking.maskNumber(""))
    }

    @Test
    fun maskNumber_nonDigitsPreservedInPlace_last3DigitsOfWholeNumberVisible() {
        // Corrected formatted expectation under the last-3 rule; see header.
        assertEquals("+* (***) ***-*567", Masking.maskNumber("+1 (555) 123-4567"))
        assertEquals("(***) ***-*567", Masking.maskNumber("(555) 123-4567"))
    }

    // ------------------------------------------------------------------
    // Masking.maskName
    // ------------------------------------------------------------------

    @Test
    fun maskName_eachWordKeepsFirstCharAndStarsTheRest() {
        assertEquals("A**** S****", Masking.maskName("Alice Smith"))
        assertEquals("B**", Masking.maskName("Bob"))
        assertEquals("A B*", Masking.maskName("A Bo"))
        assertEquals("A", Masking.maskName("A"))
        assertEquals("", Masking.maskName(""))
    }

    // ------------------------------------------------------------------
    // Masking.maskText
    // ------------------------------------------------------------------

    @Test
    fun maskText_runOfFourOrMoreDigits_maskedLikeMaskNumberPerRun() {
        assertEquals("from *******567 ok", Masking.maskText("from 5551234567 ok"))
        assertEquals("code *234 end", Masking.maskText("code 1234 end"))
        assertEquals("**345 and *789", Masking.maskText("12345 and 6789"))
    }

    @Test
    fun maskText_shortRunsAndTextWithoutDigits_unchanged() {
        assertEquals("code 486", Masking.maskText("code 486"))
        assertEquals("no digits here", Masking.maskText("no digits here"))
        assertEquals("", Masking.maskText(""))
    }

    // ------------------------------------------------------------------
    // RetentionPolicy
    // ------------------------------------------------------------------

    @Test
    fun retentionPolicy_cutoffAndExpiryBoundary() {
        assertEquals(7_000L, RetentionPolicy.cutoff(nowMs = 10_000L, maxAgeMs = 3_000L))
        // Default maxAgeMs = 30 days = 2_592_000_000 ms.
        assertEquals(408_000_000L, RetentionPolicy.cutoff(nowMs = 3_000_000_000L))

        // Exactly at cutoff is NOT expired; 1 ms before it is.
        assertFalse(RetentionPolicy.isExpired(tsWallMs = 7_000L, nowMs = 10_000L, maxAgeMs = 3_000L))
        assertTrue(RetentionPolicy.isExpired(tsWallMs = 6_999L, nowMs = 10_000L, maxAgeMs = 3_000L))
        assertFalse(RetentionPolicy.isExpired(tsWallMs = 7_001L, nowMs = 10_000L, maxAgeMs = 3_000L))

        // Same boundary with the default maxAgeMs (cutoff = 408_000_000 above).
        assertFalse(RetentionPolicy.isExpired(tsWallMs = 408_000_000L, nowMs = 3_000_000_000L))
        assertTrue(RetentionPolicy.isExpired(tsWallMs = 407_999_999L, nowMs = 3_000_000_000L))
    }

    @Test
    fun retentionPolicy_overSizeLimitBoundaryAndDefault() {
        // Exactly at the limit is NOT over; 1 byte over is.
        assertFalse(RetentionPolicy.overSizeLimit(dbBytes = 12_000L, walBytes = 8_000L, maxBytes = 20_000L))
        assertTrue(RetentionPolicy.overSizeLimit(dbBytes = 12_000L, walBytes = 8_001L, maxBytes = 20_000L))
        assertFalse(RetentionPolicy.overSizeLimit(dbBytes = 12_000L, walBytes = 7_999L, maxBytes = 20_000L))

        // Default maxBytes = 20 MiB = 20_971_520 bytes.
        assertFalse(RetentionPolicy.overSizeLimit(dbBytes = 20_971_520L, walBytes = 0L))
        assertTrue(RetentionPolicy.overSizeLimit(dbBytes = 20_971_521L, walBytes = 0L))
        assertFalse(RetentionPolicy.overSizeLimit(dbBytes = 0L, walBytes = 0L))
    }

    // ------------------------------------------------------------------
    // KeyDecision / EventLogKeyState
    // ------------------------------------------------------------------

    @Test
    fun keyDecision_allEightCombinations_partitionBySpecRules() {
        // blobExists && unwrapSucceeded -> READY (databaseExists irrelevant).
        assertEquals(EventLogKeyState.READY, KeyDecision.decide(blobExists = true, unwrapSucceeded = true, databaseExists = true))
        assertEquals(EventLogKeyState.READY, KeyDecision.decide(blobExists = true, unwrapSucceeded = true, databaseExists = false))
        // blobExists && !unwrapSucceeded -> QUARANTINED.
        assertEquals(EventLogKeyState.QUARANTINED, KeyDecision.decide(blobExists = true, unwrapSucceeded = false, databaseExists = true))
        assertEquals(EventLogKeyState.QUARANTINED, KeyDecision.decide(blobExists = true, unwrapSucceeded = false, databaseExists = false))
        // !blobExists && databaseExists -> QUARANTINED (unwrapSucceeded irrelevant).
        assertEquals(EventLogKeyState.QUARANTINED, KeyDecision.decide(blobExists = false, unwrapSucceeded = true, databaseExists = true))
        assertEquals(EventLogKeyState.QUARANTINED, KeyDecision.decide(blobExists = false, unwrapSucceeded = false, databaseExists = true))
        // !blobExists && !databaseExists -> FIRST_RUN.
        assertEquals(EventLogKeyState.FIRST_RUN, KeyDecision.decide(blobExists = false, unwrapSucceeded = true, databaseExists = false))
        assertEquals(EventLogKeyState.FIRST_RUN, KeyDecision.decide(blobExists = false, unwrapSucceeded = false, databaseExists = false))
    }

    // ------------------------------------------------------------------
    // BoundedEventQueue
    // ------------------------------------------------------------------

    @Test
    fun boundedQueue_capacity2_dropNewestKeepsQueuedOrderAndCountsOverflow() {
        runBlocking {
            val queue = BoundedEventQueue<String>(capacity = 2)
            assertEquals(2, queue.capacity)
            assertTrue(queue.offer("a"))
            assertTrue(queue.offer("b"))
            assertFalse(queue.offer("c"))
            assertEquals(1L, queue.overflowCount)
            // A second dropped offer is also counted, and queued items are kept.
            assertFalse(queue.offer("d"))
            assertEquals(2L, queue.overflowCount)

            // Order preserved; dropped items are never delivered.
            // (No third receive(): its behaviour on an empty queue is not
            // specified in the brief, so it is deliberately not asserted.)
            assertEquals("a", queue.receive())
            assertEquals("b", queue.receive())
        }
    }

    // ------------------------------------------------------------------
    // RetentionPruner
    // ------------------------------------------------------------------

    @Test
    fun pruner_agePhase_repeatsUntilShortBatch_thenNoSizeWorkWhenUnderLimit() {
        runBlocking {
            val events = mutableListOf<String>()
            val store = FakeRetentionStore(
                ageResults = listOf(500, 500, 120),
                events = events
            )
            var checkpointCalls = 0
            val pruner = RetentionPruner(
                store = store,
                fileBytes = { 0L },
                checkpoint = { checkpointCalls++; events.add("checkpoint") },
                diag = { }
            )

            pruner.prune(nowMs = 10_000L, maxAgeMs = 3_000L, maxBytes = 20_971_520L, batch = 500)

            // [500, 500, 120] with batch 500: exactly 3 age calls, cutoff 7_000.
            assertEquals(3, store.ageCalls)
            assertEquals(listOf(7_000L, 7_000L, 7_000L), store.ageCutoffs)
            assertEquals(listOf(500, 500, 500), store.ageBatches)
            // Size phase does no deletions and no checkpoints at 0 bytes.
            assertEquals(0, store.oldestCalls)
            assertEquals(0, checkpointCalls)
            assertEquals(listOf("age", "age", "age"), events)
        }
    }

    @Test
    fun pruner_agePhaseRunsBeforeSizePhase() {
        runBlocking {
            val events = mutableListOf<String>()
            val store = FakeRetentionStore(
                ageResults = listOf(500, 500, 120),
                oldestResults = listOf(500),
                events = events
            )
            val fileBytes = SequenceFileBytes(listOf(25L * 1024 * 1024, 19L * 1024 * 1024))
            var checkpointCalls = 0
            val pruner = RetentionPruner(
                store = store,
                fileBytes = fileBytes::next,
                checkpoint = { checkpointCalls++; events.add("checkpoint") },
                diag = { }
            )

            pruner.prune(nowMs = 10_000L, maxAgeMs = 3_000L, maxBytes = 20L * 1024 * 1024, batch = 500)

            assertEquals(3, store.ageCalls)
            assertEquals(1, store.oldestCalls)
            assertEquals(1, checkpointCalls)
            assertEquals(listOf("age", "age", "age", "oldest", "checkpoint"), events)
        }
    }

    @Test
    fun pruner_sizePhase_fileBytes25Then21Then19MB_twoOldestAndTwoCheckpoints() {
        runBlocking {
            val events = mutableListOf<String>()
            val store = FakeRetentionStore(
                ageResults = listOf(0),
                oldestResults = listOf(500, 500),
                events = events
            )
            val fileBytes = SequenceFileBytes(
                listOf(25L * 1024 * 1024, 21L * 1024 * 1024, 19L * 1024 * 1024)
            )
            var checkpointCalls = 0
            val pruner = RetentionPruner(
                store = store,
                fileBytes = fileBytes::next,
                checkpoint = { checkpointCalls++; events.add("checkpoint") },
                diag = { }
            )

            // Defaults: maxAgeMs = MAX_AGE_MS, maxBytes = MAX_TOTAL_BYTES (20 MiB),
            // batch = PRUNE_BATCH (500). Cutoff = 3_000_000_000 - 2_592_000_000.
            pruner.prune(nowMs = 3_000_000_000L)

            assertEquals(1, store.ageCalls)
            assertEquals(listOf(408_000_000L), store.ageCutoffs)
            assertEquals(listOf(500), store.ageBatches)
            // 25 MiB > 20 MiB and 21 MiB > 20 MiB delete; 19 MiB stops the loop.
            assertEquals(2, store.oldestCalls)
            assertEquals(listOf(500, 500), store.oldestBatches)
            assertEquals(2, checkpointCalls)
            assertEquals(listOf("age", "oldest", "checkpoint", "oldest", "checkpoint"), events)
        }
    }

    @Test
    fun pruner_throwingAgeStore_returnsNormallyAndCallsDiag() {
        val events = mutableListOf<String>()
        val store = FakeRetentionStore(
            ageFailure = RuntimeException("boom-age"),
            events = events
        )
        val diagMessages = mutableListOf<String>()
        val pruner = RetentionPruner(
            store = store,
            fileBytes = { 0L },
            checkpoint = { },
            diag = { diagMessages.add(it) }
        )

        assertPruneReturnsNormally(pruner, nowMs = 10_000L, maxAgeMs = 3_000L, maxBytes = 20_971_520L, batch = 500)

        assertEquals(1, store.ageCalls)
        assertEquals(0, store.oldestCalls)
        assertTrue("diag must be called when the store throws", diagMessages.isNotEmpty())
    }

    @Test
    fun pruner_throwingOldestStore_returnsNormallyAndCallsDiag() {
        val store = FakeRetentionStore(
            ageResults = listOf(0),
            oldestFailure = RuntimeException("boom-oldest")
        )
        val diagMessages = mutableListOf<String>()
        val pruner = RetentionPruner(
            store = store,
            fileBytes = { 25L * 1024 * 1024 },
            checkpoint = { },
            diag = { diagMessages.add(it) }
        )

        assertPruneReturnsNormally(pruner, nowMs = 10_000L, maxAgeMs = 3_000L, maxBytes = 20L * 1024 * 1024, batch = 500)

        assertEquals(1, store.oldestCalls)
        assertTrue("diag must be called when the store throws", diagMessages.isNotEmpty())
    }

    @Test
    fun pruner_throwingFileBytes_returnsNormallyAndCallsDiag() {
        val store = FakeRetentionStore(ageResults = listOf(0))
        val diagMessages = mutableListOf<String>()
        val pruner = RetentionPruner(
            store = store,
            fileBytes = { throw RuntimeException("boom-bytes") },
            checkpoint = { },
            diag = { diagMessages.add(it) }
        )

        assertPruneReturnsNormally(pruner, nowMs = 10_000L, maxAgeMs = 3_000L, maxBytes = 20L * 1024 * 1024, batch = 500)

        assertEquals(0, store.oldestCalls)
        assertTrue("diag must be called when fileBytes throws", diagMessages.isNotEmpty())
    }

    @Test
    fun pruner_throwingCheckpoint_returnsNormallyAndCallsDiag() {
        val store = FakeRetentionStore(
            ageResults = listOf(0),
            oldestResults = listOf(500, 500)
        )
        val fileBytes = SequenceFileBytes(listOf(25L * 1024 * 1024, 19L * 1024 * 1024))
        var checkpointCalls = 0
        val diagMessages = mutableListOf<String>()
        val pruner = RetentionPruner(
            store = store,
            fileBytes = fileBytes::next,
            checkpoint = { checkpointCalls++; throw RuntimeException("boom-checkpoint") },
            diag = { diagMessages.add(it) }
        )

        assertPruneReturnsNormally(pruner, nowMs = 10_000L, maxAgeMs = 3_000L, maxBytes = 20L * 1024 * 1024, batch = 500)

        assertEquals(1, store.oldestCalls)
        assertEquals(1, checkpointCalls)
        assertTrue("diag must be called when checkpoint throws", diagMessages.isNotEmpty())
    }

    // ------------------------------------------------------------------
    // EventLogSanitizer
    // ------------------------------------------------------------------

    @Test
    fun sanitizer_nullBlankAndTrim() {
        assertSanitizeBoth(null, null)
        assertSanitizeBoth("", null)
        assertSanitizeBoth("   ", null)
        assertSanitizeBoth("  hello  ", "hello")
        assertSanitizeBoth("a  b", "a  b")
    }

    @Test
    fun sanitizer_crAndLfEachBecomeSingleSpace() {
        assertSanitizeBoth("hello\nworld", "hello world")
        assertSanitizeBoth("hello\rworld", "hello world")
        assertSanitizeBoth("\nhello\n", "hello")
        assertSanitizeBoth("\n", null)
        // Note: a CRLF pair ("\r\n") is deliberately not asserted here:
        // the brief does not say whether a pair collapses to one space
        // or each character is replaced individually (see FINDINGS.md).
    }

    @Test
    fun sanitizer_truncatesToExactly120Chars() {
        val expected120 = "a".repeat(120)
        assertEquals(expected120, EventLogSanitizer.sanitizePhrase("a".repeat(121)))
        assertEquals(expected120, EventLogSanitizer.sanitizeDetail("a".repeat(121)))
        assertEquals(120, EventLogSanitizer.sanitizePhrase("a".repeat(121))!!.length)
        assertEquals(120, EventLogSanitizer.sanitizeDetail("a".repeat(121))!!.length)
        assertSanitizeBoth(expected120, expected120)
    }

    // ------------------------------------------------------------------
    // EventLogRow
    // ------------------------------------------------------------------

    @Test
    fun eventLogRow_onlyRequiredFields_everyOptionalFieldIsNullAndIdIsZero() {
        val row = EventLogRow(
            tsWallMs = 1_234L,
            tsElapsedMs = 5_678L,
            kind = "call_started"
        )

        assertEquals(0L, row.id)
        assertEquals(1_234L, row.tsWallMs)
        assertEquals(5_678L, row.tsElapsedMs)
        assertEquals("call_started", row.kind)
        assertNull(row.direction)
        assertNull(row.lineRef)
        assertNull(row.callId)
        assertNull(row.outcome)
        assertNull(row.sipCode)
        assertNull(row.sipReasonPhrase)
        assertNull(row.q850Cause)
        assertNull(row.androidDisconnectCode)
        assertNull(row.detail)
    }

    // ------------------------------------------------------------------
    // Helpers and fakes (test-local only)
    // ------------------------------------------------------------------

    private fun assertSanitizeBoth(raw: String?, expected: String?) {
        assertEquals(expected, EventLogSanitizer.sanitizePhrase(raw))
        assertEquals(expected, EventLogSanitizer.sanitizeDetail(raw))
    }

    /**
     * JUnit 4 has no assertDoesNotThrow/assertNoThrow (that is JUnit 5):
     * calling prune must simply return; any escape is an explicit failure.
     */
    private fun assertPruneReturnsNormally(
        pruner: RetentionPruner,
        nowMs: Long,
        maxAgeMs: Long,
        maxBytes: Long,
        batch: Int
    ) {
        try {
            runBlocking {
                pruner.prune(nowMs = nowMs, maxAgeMs = maxAgeMs, maxBytes = maxBytes, batch = batch)
            }
        } catch (t: Throwable) {
            fail("prune must return normally and report via diag, but threw: $t")
        }
    }
}

private class FakeRetentionStore(
    private val ageResults: List<Int> = emptyList(),
    private val oldestResults: List<Int> = emptyList(),
    private val events: MutableList<String> = mutableListOf(),
    private val ageFailure: RuntimeException? = null,
    private val oldestFailure: RuntimeException? = null
) : RetentionStore {

    var ageCalls = 0
    var oldestCalls = 0
    val ageCutoffs = mutableListOf<Long>()
    val ageBatches = mutableListOf<Int>()
    val oldestBatches = mutableListOf<Int>()

    private var ageIndex = 0
    private var oldestIndex = 0

    override suspend fun deleteOlderThan(cutoffMs: Long, batch: Int): Int {
        ageCalls++
        ageCutoffs.add(cutoffMs)
        ageBatches.add(batch)
        events.add("age")
        ageFailure?.let { throw it }
        return if (ageIndex < ageResults.size) ageResults[ageIndex++] else 0
    }

    override suspend fun deleteOldest(batch: Int): Int {
        oldestCalls++
        oldestBatches.add(batch)
        events.add("oldest")
        oldestFailure?.let { throw it }
        return if (oldestIndex < oldestResults.size) oldestResults[oldestIndex++] else 0
    }
}

private class SequenceFileBytes(private val values: List<Long>) {

    var calls = 0

    private var index = 0

    fun next(): Long {
        calls++
        return if (index < values.size) values[index++] else values.last()
    }
}
