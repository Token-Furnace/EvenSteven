package org.evensteven.phone.ui

import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallFailureDisplay
import org.evensteven.phone.model.CallFailureFields
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #833 tests-only slice J4b: Recents FAILED-row reason segments per the
 * Steve+Shri layout agreement -- reasonMain (reason exactly as reported) then
 * reasonCode (small code line) between the number and the time; non-failed
 * rows keep the default-null segments and stay unchanged.
 *
 * The row wiring itself lives in RecentsTab (Compose); this test re-derives it
 * read-only exactly as the row does ([CallFailureDisplay] on the record's
 * captured failure cause chain) and pins the subtitle/TalkBack outcome.
 * Cellular small-code wording "code N" family is interim PENDING-SHRI-RULING;
 * plumbing/layout is exact.
 */
class RecentRowFailureReasonTest {

    private fun record(
        direction: CallDirection = CallDirection.FAILED,
        transport: CallTransportType = CallTransportType.SIP,
        fields: CallFailureFields? = null,
        name: String = "Remote",
        number: String = "+15550100",
        lineLabel: String = "SIM 1",
        durationSec: Long = 32L
    ): UnifiedCallRecord = UnifiedCallRecord(
        uniqueKey = "rec-1",
        transportType = transport,
        lineId = null,
        lineLabel = lineLabel,
        remoteNumber = number,
        remoteName = name,
        nameSource = CallerNameSource.UNKNOWN,
        direction = direction,
        timestampMs = 1_700_000_000_000L,
        durationSec = durationSec,
        failureFields = fields
    )

    /** Read-only mirror of the RecentsTab row wiring: default null when the call did not fail. */
    private fun reasonSegments(rec: UnifiedCallRecord): Pair<String?, String?> =
        rec.failureFields?.let { fields ->
            CallFailureDisplay.lines(
                fields, rec.transportType,
                CallFailureDisplay.Words("Call not connected", "Call declined", "Number not found")
            ).let { it.main to it.small }
        } ?: Pair(null, null)

    private fun subtitleFor(rec: UnifiedCallRecord, timeText: String = "10:00"): String {
        val (reasonMain, reasonCode) = reasonSegments(rec)
        val numberAppend = recentNumberToAppend(rec)
        return buildRecentSubtitle(
            lineLabel = rec.lineLabel,
            timeText = timeText,
            durationSec = rec.durationSec,
            sourceLabelWord = null,
            numberAppend = numberAppend,
            reasonMain = reasonMain,
            reasonCode = reasonCode
        )
    }

    @Test
    fun failedSipRow_subtitleContainsReasonMainThenReasonCodeBetweenNumberAndTime() {
        val rec = record(
            transport = CallTransportType.SIP,
            fields = CallFailureFields(
                sipStatus = 503,
                sipPhrase = "Service Unavailable",
                sipReasonProtocol = "Q.850",
                sipReasonCause = 34,
                sipReasonText = "No Circuit Available"
            )
        )
        val subtitle = subtitleFor(rec)
        assertEquals(
            "SIM 1 • +15550100 • Service Unavailable • SIP 503 · Q.850 34 • 10:00 • 32s",
            subtitle
        )
        // reasonMain then reasonCode, both between the number and the time.
        val number = subtitle.indexOf("+15550100")
        val reasonMain = subtitle.indexOf("Service Unavailable")
        val reasonCode = subtitle.indexOf("SIP 503 · Q.850 34")
        val time = subtitle.indexOf("10:00")
        assertTrue(number >= 0 && reasonMain > number)
        assertTrue(reasonCode > reasonMain)
        assertTrue(time > reasonCode)
    }

    @Test
    fun failedCellularRow_reasonMainOsLabelThenSmallCodeNFamilyBetweenNumberAndTime() {
        val rec = record(
            transport = CallTransportType.CELLULAR,
            fields = CallFailureFields(
                telecomCode = 5,
                telecomLabel = "Number unobtainable"
            )
        )
        val subtitle = subtitleFor(rec)
        assertEquals(
            "SIM 1 • +15550100 • Number unobtainable • code 5 • 10:00 • 32s",
            subtitle
        )
        val number = subtitle.indexOf("+15550100")
        val reasonMain = subtitle.indexOf("Number unobtainable")
        val reasonCode = subtitle.indexOf("code 5")
        val time = subtitle.indexOf("10:00")
        assertTrue(number >= 0 && reasonMain > number)
        assertTrue(reasonCode > reasonMain)
        assertTrue(time > reasonCode)
    }

    @Test
    fun failedRowUnknownCause_mainCallNotConnectedSegment_reasonCodeKeptBetweenNumberAndTime() {
        val rec = record(
            transport = CallTransportType.CELLULAR,
            fields = CallFailureFields(telecomCode = 7)
        )
        val (main, code) = reasonSegments(rec)
        // No reason text reported: the row shows the vague/unknown main
        // segment "Call not connected" (Shri correction 13:32Z) with the code
        // segment after it - never the bare code as main, never "Call failed".
        assertEquals("Call not connected", main)
        assertEquals("code 7", code)
        val subtitle = subtitleFor(rec)
        assertFalse(subtitle.contains("Call failed"))
        val number = subtitle.indexOf("+15550100")
        val reasonMain = subtitle.indexOf("Call not connected")
        val reasonCode = subtitle.indexOf("code 7")
        val time = subtitle.indexOf("10:00")
        assertTrue(number >= 0 && reasonMain > number)
        assertTrue(reasonCode > reasonMain)
        assertTrue(time > reasonCode)
    }

    @Test
    fun nonFailedRows_reasonSegmentsDefaultNull_subtitleUnchanged() {
        val answered = record(direction = CallDirection.INCOMING, fields = null)
        val (main, code) = reasonSegments(answered)
        assertNull(main)
        assertNull(code)
        assertEquals("SIM 1 • +15550100 • 10:00 • 32s", subtitleFor(answered))

        // A FAILED-direction row without a captured cause chain keeps the default nulls too.
        val failedNoCause = record(direction = CallDirection.FAILED, fields = null)
        val (main2, code2) = reasonSegments(failedNoCause)
        assertNull(main2)
        assertNull(code2)
        assertEquals("SIM 1 • +15550100 • 10:00 • 32s", subtitleFor(failedNoCause))

        // Landed failure-carry fields default to null on non-failed records.
        val plain = UnifiedCallRecord(
            uniqueKey = "rec-plain",
            transportType = CallTransportType.CELLULAR,
            lineId = null,
            lineLabel = "SIM 1",
            remoteNumber = "+15550100",
            remoteName = "Remote",
            direction = CallDirection.INCOMING,
            timestampMs = 1_700_000_000_000L,
            durationSec = 0L
        )
        assertNull(plain.failureFields)
        assertNull(plain.failureVerbatim)
        assertNull(plain.failureReasonMain)
        assertNull(plain.failureCodeLine)
    }

    @Test
    fun failedRowTalkBack_carriesReasonSegmentsViaSubtitle() {
        val rec = record(
            transport = CallTransportType.SIP,
            fields = CallFailureFields(sipStatus = 503, sipPhrase = "Service Unavailable")
        )
        val subtitle = subtitleFor(rec)
        val description = recentRowContentDescription("Remote", subtitle, null, "10:00")
        assertTrue(description.contains("Service Unavailable"))
        assertTrue(description.contains("SIP 503"))
        assertTrue(description.contains("10:00"))
    }

    @Test
    fun failedRow_sourceLabelStillWinsSubtitleSpace_overReasonSegmentsOrder() {
        val rec = record(
            transport = CallTransportType.CELLULAR,
            fields = CallFailureFields(telecomCode = 5, telecomLabel = "Number unobtainable"),
            name = "Alice"
        )
        // CONTACT source label: number append dropped, source word third, reason segments still between source and time.
        val labeled = rec.copy(nameSource = CallerNameSource.CONTACT)
        val (reasonMain, reasonCode) = reasonSegments(labeled)
        val subtitle = buildRecentSubtitle(
            lineLabel = labeled.lineLabel,
            timeText = "10:00",
            durationSec = labeled.durationSec,
            sourceLabelWord = "Contact",
            numberAppend = recentNumberToAppend(labeled),
            reasonMain = reasonMain,
            reasonCode = reasonCode
        )
        assertEquals(
            "SIM 1 • Contact • Number unobtainable • code 5 • 10:00 • 32s",
            subtitle
        )
    }
}
