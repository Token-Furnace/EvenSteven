package org.evensteven.phone.eventlog

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Host-JVM tests for the Android-free #851 logic. Room/SQLCipher round-trip,
 * Keystore and writer-thread tests need an Android runtime (no Robolectric in
 * this repo, phones off limits): they are OWED as instrumentation, not faked.
 */
class EventLogPureLogicTest {

    // ---- limits -----------------------------------------------------------

    @Test
    fun limitsMatchTheAgreedDefaults() {
        assertEquals(30L * 24 * 60 * 60 * 1000, EventLogLimits.MAX_AGE_MS)
        assertEquals(20L * 1024 * 1024, EventLogLimits.MAX_TOTAL_BYTES)
        assertEquals(500, EventLogLimits.PRUNE_BATCH)
        assertEquals(256, EventLogLimits.WRITE_QUEUE_CAPACITY)
    }

    // ---- masking ----------------------------------------------------------

    @Test
    fun maskNumberKeepsOnlyTheLastThreeDigits() {
        assertEquals("+* (***) ***-*567", Masking.maskNumber("+1 (555) 123-4567"))
        assertEquals("*******567", Masking.maskNumber("5551234567"))
        assertEquals("12", Masking.maskNumber("12"))
        assertEquals("", Masking.maskNumber(""))
        assertEquals("abc", Masking.maskNumber("abc"))
        assertEquals("+1", Masking.maskNumber("+1"))
    }

    @Test
    fun maskNameKeepsInitialsOnly() {
        assertEquals("A**** S****", Masking.maskName("Alice Smith"))
        assertEquals("", Masking.maskName(""))
        assertEquals("A", Masking.maskName("A"))
        assertEquals("A**** S****", Masking.maskName("Alice  Smith"))
    }

    @Test
    fun maskTextMasksEveryLongDigitRun() {
        assertEquals("from *******567 ok", Masking.maskText("from 5551234567 ok"))
        assertEquals("code 486", Masking.maskText("code 486"))
        assertEquals(
            "* *******567 and * *******777",
            Masking.maskText("1 5551234567 and 2 9998887777"),
        )
        // A formatted number is masked as one span, not per short group.
        assertEquals("peer +* (***) ***-*567 said hi", Masking.maskText("peer +1 (555) 123-4567 said hi"))
    }

    @Test
    fun maskTextMasksUnicodeDigits() {
        // Arabic-Indic digits are Unicode decimal digits (\p{Nd}); a masker
        // limited to ASCII would leak the whole number.
        assertEquals("*****٦٧٨", Masking.maskText("١٢٣٤٥٦٧٨"))
    }

    // ---- retention arithmetic --------------------------------------------

    @Test
    fun retentionBoundariesAreStrict() {
        val now = 1_000_000_000L
        val cutoff = RetentionPolicy.cutoff(now)
        assertFalse(RetentionPolicy.isExpired(cutoff, now))
        assertTrue(RetentionPolicy.isExpired(cutoff - 1, now))
        assertFalse(RetentionPolicy.overSizeLimit(10L, 10L, 20L))
        assertTrue(RetentionPolicy.overSizeLimit(10L, 11L, 20L))
        assertTrue(RetentionPolicy.overSizeLimit(EventLogLimits.MAX_TOTAL_BYTES, 1))
    }

    // ---- key-loss decision ------------------------------------------------

    @Test
    fun keyDecisionNeverTreatsLostKeyAsFirstRun() {
        assertEquals(EventLogKeyState.READY, KeyDecision.decide(true, true, true))
        assertEquals(EventLogKeyState.QUARANTINED, KeyDecision.decide(true, false, true))
        assertEquals(EventLogKeyState.QUARANTINED, KeyDecision.decide(true, false, false))
        assertEquals(EventLogKeyState.QUARANTINED, KeyDecision.decide(false, false, true))
        assertEquals(EventLogKeyState.FIRST_RUN, KeyDecision.decide(false, false, false))
    }

    // ---- bounded queue ----------------------------------------------------

    @Test
    fun boundedQueueDropsNewestAndCounts() = runBlocking {
        val queue = BoundedEventQueue<String>(capacity = 2)
        assertTrue(queue.offer("a"))
        assertTrue(queue.offer("b"))
        assertFalse("full queue must drop the new event", queue.offer("c"))
        assertEquals(1L, queue.overflowCount)
        assertEquals("a", queue.receive())
        assertEquals("b", queue.receive())
        queue.close()
        assertNull(queue.receiveCatching())
        assertFalse(queue.offer("after-close"))
        assertEquals("close is not an overflow", 1L, queue.overflowCount)
    }

    // ---- retention pruner -------------------------------------------------

    private class FakeStore(
        private val age: ArrayDeque<Int> = ArrayDeque(),
        private val oldest: ArrayDeque<Int> = ArrayDeque(),
    ) : RetentionStore {
        val ageCalls = mutableListOf<Pair<Long, Int>>()
        val oldestCalls = mutableListOf<Int>()
        var throwOnAge = false
        var throwOnOldest = false

        override suspend fun deleteOlderThan(cutoffMs: Long, batch: Int): Int {
            ageCalls += cutoffMs to batch
            if (throwOnAge) error("age boom")
            return age.removeFirstOrNull() ?: 0
        }

        override suspend fun deleteOldest(batch: Int): Int {
            oldestCalls += batch
            if (throwOnOldest) error("oldest boom")
            return oldest.removeFirstOrNull() ?: 0
        }
    }

    @Test
    fun prunerDeletesByAgeInBatchesThenBySizeWithCheckpoints() = runBlocking {
        val store = FakeStore(
            age = ArrayDeque(listOf(500, 500, 120)),
            oldest = ArrayDeque(listOf(500, 500)),
        )
        val sizes = ArrayDeque(listOf(25L, 21L, 19L))
        var checkpoints = 0
        val pruner = RetentionPruner(
            store = store,
            fileBytes = { sizes.removeFirst() },
            checkpoint = { checkpoints++ },
        )
        pruner.prune(nowMs = 1_000_000_000L, maxBytes = 20L)

        assertEquals(3, store.ageCalls.size)
        assertEquals(listOf(500, 500), store.oldestCalls)
        assertEquals(2, checkpoints)
    }

    @Test
    fun prunerStopsWhenStoreIsEmptyEvenIfFileStaysLarge() = runBlocking {
        val store = FakeStore()
        val messages = mutableListOf<String>()
        val pruner = RetentionPruner(
            store = store,
            fileBytes = { 25L },
            diag = { messages += it },
        )
        pruner.prune(nowMs = 1_000_000_000L, maxBytes = 20L)
        assertEquals(1, store.oldestCalls.size)
        assertTrue(messages.any { it.contains("store empty") })
    }

    @Test
    fun prunerNeverThrows() = runBlocking {
        val store = FakeStore().apply {
            throwOnAge = true
            throwOnOldest = true
        }
        val messages = mutableListOf<String>()
        val pruner = RetentionPruner(
            store = store,
            fileBytes = { 25L },
            diag = { messages += it },
        )
        pruner.prune(nowMs = 1_000_000_000L, maxBytes = 20L)
        assertTrue(messages.any { it.contains("age prune failed") })
        assertTrue(messages.any { it.contains("size prune failed") })
    }

    // ---- sanitizing -------------------------------------------------------

    @Test
    fun sanitizerBoundsAndFlattens() {
        assertNull(EventLogSanitizer.sanitizePhrase(null))
        assertNull(EventLogSanitizer.sanitizePhrase("   "))
        assertEquals("a b", EventLogSanitizer.sanitizePhrase("a\nb"))
        val long = "x".repeat(500)
        assertEquals(EventLogLimits.REASON_PHRASE_MAX_CHARS, EventLogSanitizer.sanitizePhrase(long)!!.length)
        assertEquals(EventLogLimits.DETAIL_MAX_CHARS, EventLogSanitizer.sanitizeDetail(long)!!.length)
    }

    // ---- event -> row -----------------------------------------------------

    @Test
    fun debugTierDetailIsDroppedInRelease() {
        val event = EventLogEvent(
            kind = EventKind.CALL,
            callId = "call-1",
            outcome = "FAILED",
            sipCode = 486,
            sipReasonPhrase = "Busy Here",
            detail = "debug text",
        )
        val release = event.toRow(1L, 2L, detailTierEnabled = false)
        assertNull(release.detail)
        assertEquals(486, release.sipCode)

        val debug = event.toRow(1L, 2L, detailTierEnabled = true)
        assertEquals("debug text", debug.detail)
    }

    @Test
    fun nonDebugTierDetailSurvivesRelease() {
        val event = EventLogEvent(
            kind = EventKind.SYSTEM,
            detail = "always stored",
            detailIsDebugTier = false,
        )
        assertEquals("always stored", event.toRow(1L, 2L, detailTierEnabled = false).detail)
    }

    @Test
    fun codesAreValidated() {
        assertThrows(IllegalArgumentException::class.java) {
            EventLogEvent(kind = EventKind.CALL, sipCode = 99)
        }
        assertThrows(IllegalArgumentException::class.java) {
            EventLogEvent(kind = EventKind.CALL, sipCode = 700)
        }
        assertThrows(IllegalArgumentException::class.java) {
            EventLogEvent(kind = EventKind.CALL, q850Cause = 128)
        }
    }

    @Test
    fun rowOptionalFieldsDefaultToNull() {
        val row = EventLogRow(tsWallMs = 1L, tsElapsedMs = 2L, kind = "SYSTEM")
        assertEquals(0L, row.id)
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

    // ---- export -----------------------------------------------------------

    private val fullRow = EventLogRow(
        id = 7,
        tsWallMs = 1000,
        tsElapsedMs = 42,
        kind = "CALL",
        direction = "INCOMING",
        lineRef = "acct-1",
        callId = "call-9",
        outcome = "FAILED",
        sipCode = 486,
        sipReasonPhrase = "Busy Here",
        q850Cause = 17,
        androidDisconnectCode = 5,
        detail = "from 5551234567",
    )

    @Test
    fun exportMasksNumbersInDetail() {
        assertEquals(
            "id=7 ts_wall_ms=1000 ts_elapsed_ms=42 kind=CALL direction=INCOMING " +
                "line_ref=\"acct-1\" call_id=\"call-9\" outcome=FAILED sip_code=486 " +
                "sip_reason_phrase=\"Busy Here\" q850_cause=17 android_disconnect_code=5 " +
                "detail=\"from *******567\"",
            EventLogExport.formatEvent(fullRow, masked = true),
        )
    }

    @Test
    fun exportUnmaskedKeepsTheNumber() {
        assertTrue(EventLogExport.formatEvent(fullRow, masked = false).contains("detail=\"from 5551234567\""))
    }

    @Test
    fun exportMasksNumbersInsideSipReasonPhrase() {
        // Reason phrases are server free text and can echo a number or URI.
        val row = fullRow.copy(sipReasonPhrase = "480 Temporarily Unavailable for 5551234567")
        val masked = EventLogExport.formatEvent(row, masked = true)
        assertTrue(masked.contains("sip_reason_phrase=\"480 Temporarily Unavailable for *******567\""))
        assertFalse(masked.contains("5551234567"))
        // Codes stay verbatim: the phrase's leading code is not a number span.
        assertTrue(masked.contains("sip_code=486"))
        assertEquals(
            "\"480 Temporarily Unavailable for 5551234567\"",
            EventLogExport.formatEvent(row, masked = false)
                .substringAfter("sip_reason_phrase=")
                .substringBefore(" q850_cause="),
        )
    }

    @Test
    fun exportHeaderIsHonestPerMode() {
        assertEquals(EventLogExport.HEADER, EventLogExport.export(listOf(fullRow)).lineSequence().first())
        assertEquals(
            EventLogExport.HEADER_UNMASKED,
            EventLogExport.export(listOf(fullRow), masked = false).lineSequence().first(),
        )
        assertTrue(EventLogExport.HEADER_UNMASKED.contains("UNMASKED"))
        assertFalse(EventLogExport.HEADER.contains("UNMASKED"))
    }

    @Test
    fun exportOmitsNullsAndEscapesQuotes() {
        val row = EventLogRow(tsWallMs = 1, tsElapsedMs = 2, kind = "SYSTEM", detail = "say \"hi\"")
        assertEquals(
            "id=0 ts_wall_ms=1 ts_elapsed_ms=2 kind=SYSTEM detail=\"say \\\"hi\\\"\"",
            EventLogExport.formatEvent(row),
        )
    }

    @Test
    fun exportDocumentHasHeaderAndOneLinePerRow() {
        val text = EventLogExport.export(listOf(fullRow, fullRow.copy(id = 8)))
        val lines = text.trim().lines()
        assertEquals(3, lines.size)
        assertEquals(EventLogExport.HEADER, lines[0])
        assertTrue(lines[1].startsWith("id=7 "))
        assertTrue(lines[2].startsWith("id=8 "))
    }

    @Test
    fun detailMaskingHasNoBypassForNumbers() {
        val row = EventLogRow(
            tsWallMs = 1, tsElapsedMs = 2, kind = "CALL",
            detail = "peer +1 (555) 123-4567 said hi",
        )
        val line = EventLogExport.formatEvent(row)
        assertFalse(line.contains("555"))
        assertTrue(line.contains("567"))
    }

    @Test
    fun exportOfEmptyStoreKeepsHeaderOnly() {
        val text = EventLogExport.export(emptyList())
        assertNotNull(text)
        assertEquals(EventLogExport.HEADER, text.trim())
    }
}
