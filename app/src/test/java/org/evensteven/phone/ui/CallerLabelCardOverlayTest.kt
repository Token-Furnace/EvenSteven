package org.evensteven.phone.ui

import org.evensteven.phone.data.applyPersonalLabel
import org.evensteven.phone.data.callerLabelKey
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallOutcome
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * #1399: the open call card shows the label written from its dialog at once.
 *
 * The card draws [recentPersonalLabel] of the record the host published for the
 * open call. A record still holding the old label (the issue's "keeps the record
 * it was opened with") must not be what the card draws after a write. These
 * tests pin the join the host republishes through: the log row carries no label,
 * the label map carries the written value (or no key on remove), and a write
 * never mutates the record it was made from.
 *
 * The Compose wiring (dialog -> onSetLabel -> overlay) is in
 * RecentsLabelVisibleTest (androidTest), not here.
 */
class CallerLabelCardOverlayTest {

    /** A log row: personalLabel is null because the label comes from the map. */
    private fun row(label: String? = null) = UnifiedCallRecord(
        uniqueKey = "key_1",
        transportType = CallTransportType.CELLULAR,
        lineId = null,
        lineLabel = "SIM 1",
        remoteNumber = "+15550100",
        remoteName = "Alice",
        nameSource = CallerNameSource.UNKNOWN,
        direction = CallDirection.INCOMING,
        outcome = CallOutcome.ANSWERED,
        timestampMs = 1_700_000_000_000L,
        durationSec = 32L,
        personalLabel = label,
    )

    /** What the repository publishes after a write: the row plus the label map. */
    private fun publish(previous: UnifiedCallRecord, label: String): UnifiedCallRecord {
        val key = callerLabelKey(previous.remoteNumber)
        val labels = if (label.trim().isEmpty()) emptyMap() else mapOf(key to label.trim())
        // The stored row itself has no label; the map carries it.
        val base = previous.copy(personalLabel = null)
        return applyPersonalLabel(base, labels)
    }

    @Test
    fun addWritesNewLabelOnOpenCard() {
        val before = row()
        assertEquals(null, before.personalLabel)
        val after = publish(before, "Depot gate")
        assertEquals("Depot gate", recentPersonalLabel(after))
        assertNotEquals(before.personalLabel, after.personalLabel)
        assertEquals(null, before.personalLabel) // input record untouched
    }

    @Test
    fun editShowsEditedLabelOnOpenCard() {
        val before = row("Workshop van")
        val after = publish(before, "Depot gate")
        assertEquals("Depot gate", recentPersonalLabel(after))
        assertEquals("Workshop van", before.personalLabel) // old record still old
    }

    @Test
    fun removeHidesLabelOnOpenCard() {
        val before = row("Workshop van")
        val after = publish(before, "")
        assertNull(recentPersonalLabel(after))
        assertNull(after.personalLabel)
        assertEquals("Workshop van", before.personalLabel)
    }

    @Test
    fun labelIsStoredUnderCanonicalKey() {
        // The dialog writes through the canonical key, so a record that renders
        // the same number in another formatting still shows the label.
        val before = row()
        val after = publish(before, "Depot gate")
        val key = callerLabelKey("+15550100")
        val canonicalRecord = before.copy(remoteNumber = "+1 (555) 010-0", personalLabel = null)
        val published = applyPersonalLabel(canonicalRecord, mapOf(key to "Depot gate"))
        assertEquals("Depot gate", published.personalLabel)
        assertEquals("Depot gate", after.personalLabel)
    }
}