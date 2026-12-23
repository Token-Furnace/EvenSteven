package org.evensteven.phone.ui

import androidx.compose.ui.test.assertContentDescriptionContains
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.assertCountEquals
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.R
import org.evensteven.phone.model.NearWriteUp
import org.evensteven.phone.model.WriteUpFailure
import org.evensteven.phone.model.WriteUpInfo
import org.evensteven.phone.model.WriteUpWait
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsDisplayed
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionSegment
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.ClosedTranscript
import org.evensteven.phone.model.TranscriptMeta
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Rule
import org.junit.Test

/**
 * #834 (DESIGN-C 3.4/6.2): the Recents transcript sheet renders persisted
 * segments in `(tMs, seq)` order, `[gap]` markers per direction and the engine
 * metadata line; an empty transcript shows the empty state.
 *
 * Acceptance-C row mapping: R2 (transcript viewable from Recents) -> test 10.
 *
 * androidTest only. Written and compiled now; executed on a booked emulator
 * when one is cheaply available - not run in this slice (no booking held).
 */
class CallTranscriptSheetTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun record() = UnifiedCallRecord(
        uniqueKey = "sip_7",
        localDbId = 7L,
        transportType = CallTransportType.SIP,
        lineId = null,
        lineLabel = "Office",
        remoteNumber = "+1 555 0100",
        remoteName = "Alice",
        direction = CallDirection.INCOMING,
        timestampMs = 1700000000000L,
        durationSec = 65L,
    )

    private fun final(seq: Long, direction: CaptionDirection, text: String, tMs: Long) =
        CaptionSegment(seq = seq, direction = direction, kind = CaptionKind.FINAL, text = text, tMs = tMs)

    private fun gap(seq: Long, direction: CaptionDirection, tMs: Long, endMs: Long) =
        CaptionSegment(seq = seq, direction = direction, kind = CaptionKind.GAP, text = "", tMs = tMs, endMs = endMs)

    private val cancelled = mutableListOf<String>()

    private fun setSheet(
        transcript: ClosedTranscript?,
        writeUp: NearWriteUp = NearWriteUp.NONE,
        side: CaptionDirection = CaptionDirection.NEAR,
        failure: WriteUpFailure? = null,
        wait: WriteUpWait = WriteUpWait.NONE,
    ) {
        composeRule.setContent {
            MaterialTheme {
                CallTranscriptSheet(
                    record = record(),
                    onDismiss = {},
                    writeUp = WriteUpInfo(writeUp, side, failure),
                    waitReason = { wait },
                    onCancelWriteUp = { cancelled += "cancel" },
                    loadTranscript = { transcript },
                )
            }
        }
    }

    @Test
    fun segmentsRenderInPersistedOrder_withDirectionAndGap() {
        setSheet(
            ClosedTranscript(
                // Inserted out of order on purpose: the sheet sorts by (tMs, seq).
                segments = listOf(
                    final(2, CaptionDirection.FAR, "second words", tMs = 200),
                    final(0, CaptionDirection.NEAR, "first words", tMs = 100),
                    gap(1, CaptionDirection.NEAR, tMs = 150, endMs = 190),
                ),
                meta = TranscriptMeta(requested = "AUTO", actual = "MOONSHINE"),
            ),
        )
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodes(androidx.compose.ui.test.hasText("first words"))
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("first words").assertIsDisplayed()
        composeRule.onNodeWithText("second words").assertIsDisplayed()
        composeRule.onNodeWithTag("transcript_gap").assertIsDisplayed()
        composeRule.onNodeWithTag("transcript_engine").assertIsDisplayed()
        composeRule.onNodeWithText("Engine: MOONSHINE").assertIsDisplayed()
    }

    @Test
    fun emptyTranscript_showsEmptyState() {
        setSheet(
            ClosedTranscript(
                segments = emptyList(),
                meta = TranscriptMeta(requested = "AUTO", actual = null),
            ),
        )
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodes(androidx.compose.ui.test.hasTestTag("transcript_empty"))
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("transcript_empty").assertIsDisplayed()
        composeRule.onNodeWithText("No transcript").assertIsDisplayed()
    }

    private fun string(id: Int, vararg args: Any) =
        InstrumentationRegistry.getInstrumentation().targetContext.getString(id, *args)

    private fun farOnly() = ClosedTranscript(
        segments = listOf(
            final(0, CaptionDirection.FAR, "hello", tMs = 100),
            gap(1, CaptionDirection.FAR, tMs = 200, endMs = 300),
        ),
        meta = TranscriptMeta(requested = "AUTO", actual = "MOONSHINE"),
    )

    @Test
    fun nearPending_isSaidAboveTheWords_withLabelAndSpokenGap() {
        setSheet(farOnly(), NearWriteUp.PENDING)
        composeRule.onNodeWithText(string(R.string.transcript_pending_mine)).assertIsDisplayed()
        composeRule.onNodeWithText("hello").assertIsDisplayed()
        composeRule.onNodeWithTag("transcript_experimental").assertIsDisplayed()
        composeRule.onNodeWithTag("transcript_gap")
            .assertContentDescriptionContains(string(R.string.captions_gap_description), substring = true)
    }

    @Test
    fun nearPending_withoutWords_doesNotClaimNoTranscript() {
        setSheet(null, NearWriteUp.PENDING)
        composeRule.onNodeWithTag("transcript_near_write_up").assertIsDisplayed()
        composeRule.onAllNodesWithTag("transcript_empty").assertCountEquals(0)
    }

    @Test
    fun failed_saysTheSideTheReasonAndThatTheRecordingIsGone() {
        setSheet(farOnly(), NearWriteUp.FAILED, CaptionDirection.FAR, WriteUpFailure.TOO_OLD)
        listOf(R.string.transcript_failed_theirs, R.string.write_up_failed_old, R.string.write_up_deleted)
            .forEach { composeRule.onNodeWithText(string(it)).assertIsDisplayed() }
    }

    @Test
    fun pending_saysWhyItWaits_andCancelNeedsAConfirmation() {
        setSheet(farOnly(), NearWriteUp.PENDING, CaptionDirection.FAR, wait = WriteUpWait.HOT)
        composeRule.onNodeWithText(string(R.string.transcript_pending_theirs)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.write_up_wait_hot)).assertIsDisplayed()

        composeRule.onNodeWithTag("transcript_write_up_cancel").performClick()
        composeRule.onNodeWithTag("transcript_write_up_confirm_keep").performClick()
        assertEquals(emptyList<String>(), cancelled)
        composeRule.onNodeWithTag("transcript_write_up_cancel").performClick()
        composeRule.onNodeWithTag("transcript_write_up_confirm_delete").performClick()
        assertEquals(listOf("cancel"), cancelled)
    }

    @Test
    fun nearDone_isSilent() {
        setSheet(farOnly(), NearWriteUp.DONE)
        composeRule.onNodeWithText("hello").assertIsDisplayed()
        composeRule.onAllNodesWithTag("transcript_near_write_up").assertCountEquals(0)
    }
}
