package org.evensteven.phone.data

import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallOutcome
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Test

/**
 * #1399: the open call card must show the label the user just wrote from the
 * dialog at once, without waiting for the card to be reopened.
 *
 * The host resolves the open record from the live history and the repository
 * republishes it after a label write; the published record must carry the written
 * label (add/edit) or no label (remove), and the write must not mutate the record
 * it was made from. These JVM tests pin that join ([applyPersonalLabel] over the
 * caller_labels map); the Compose wiring is in RecentsLabelVisibleTest (androidTest).
 */
class CallerLabelCardRefreshTest {

    private fun record(number: String = "+15550100", label: String? = null) = UnifiedCallRecord(
        uniqueKey = "key_$number",
        transportType = CallTransportType.CELLULAR,
        lineId = null,
        lineLabel = "SIM 1",
        remoteNumber = number,
        remoteName = "Alice",
        direction = CallDirection.INCOMING,
        outcome = CallOutcome.ANSWERED,
        timestampMs = 1_700_000_000_000L,
        durationSec = 32L,
        personalLabel = label,
    )

    /** The host write: trimmed, stored under the canonical key, deleted when blank. */
    private fun writeLabel(record: UnifiedCallRecord, label: String): Map<String, String> {
        val key = callerLabelKey(record.remoteNumber)
        return if (label.trim().isEmpty()) emptyMap<String, String>() else mapOf(key to label.trim())
    }

    /** What the repository republishes: the log row (no label) plus the map. */
    private fun republish(previous: UnifiedCallRecord, label: String): UnifiedCallRecord =
        applyPersonalLabel(previous.copy(personalLabel = null), writeLabel(previous, label))

    @Test
    fun republishedRecordCarriesAddedLabel() {
        val stale = record(label = null)
        val published = republish(stale, "Depot gate")
        assertEquals("Depot gate", published.personalLabel)
        assertNotSame(stale, published)
        assertEquals(null, stale.personalLabel)
    }

    @Test
    fun republishedRecordCarriesEditedLabel() {
        val stale = record(label = "Alice")
        val published = republish(stale, "Depot gate")
        assertEquals("Depot gate", published.personalLabel)
        assertEquals("Alice", stale.personalLabel) // old record not mutated
    }

    @Test
    fun republishedRecordHasNoLabelAfterRemove() {
        val stale = record(label = "Alice")
        val published = republish(stale, "")
        assertEquals(null, published.personalLabel?.trim()?.takeIf { it.isNotEmpty() })
        assertEquals("Alice", stale.personalLabel)
    }

    @Test
    fun republishedListKeepsOpenCallAndOtherRows() {
        // The host swaps the open record for the republished one and keeps the
        // rest of the history; the open call must not be dropped or replaced.
        val open = record(number = "+15550100")
        val other = record(number = "+15550101", label = "Other")
        val published = listOf(open, other).map {
            if (it.uniqueKey == open.uniqueKey) republish(it, "Depot gate") else it
        }
        assertEquals("+15550100", published.first().remoteNumber)
        assertEquals("Depot gate", published.first().personalLabel)
        assertEquals("Other", published[1].personalLabel)
        assertEquals(2, published.size)
    }

    @Test
    fun blankWriteIsNotStoredAsLabel() {
        // Blank removes: the repository deletes the row, so the label map has no
        // key and the published record is blank (remove path).
        val stale = record(label = "Alice")
        assertEquals(emptyMap<String, String>(), writeLabel(stale, "  "))
        assertEquals(null, republish(stale, "  ").personalLabel?.trim()?.takeIf { it.isNotEmpty() })
    }
}