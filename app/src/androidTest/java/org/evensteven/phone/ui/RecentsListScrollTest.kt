package org.evensteven.phone.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import kotlinx.coroutines.runBlocking
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallOutcome
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Rule
import org.junit.Test

/**
 * Compose test for Recents list scroll-to-top behavior (#837).
 *
 * Verifies that when a new call is prepended:
 * - At top (index 0, offset 0): the new row becomes visible (scroll to top).
 * - Scrolled down (index >= 1): scroll position is preserved, new row not forced into view.
 *
 * androidTest only. Written and compiled now; executed on a booked emulator
 * when one is cheaply available — not run in this slice (no booking held).
 */
class RecentsListScrollTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun record(
        uniqueKey: String = "call_1",
        name: String = "Alice",
        number: String = "+15550100",
        timestampMs: Long = 1_700_000_000_000L,
        direction: CallDirection = CallDirection.INCOMING,
        outcome: CallOutcome = CallOutcome.UNKNOWN,
        durationSec: Long = 32L
    ) = UnifiedCallRecord(
        uniqueKey = uniqueKey,
        transportType = CallTransportType.CELLULAR,
        lineId = null,
        lineLabel = "SIM 1",
        remoteNumber = number,
        remoteName = name,
        direction = direction,
        outcome = outcome,
        timestampMs = timestampMs,
        durationSec = durationSec
    )

    private fun overflowLogs(): List<UnifiedCallRecord> = List(20) { i ->
        record("call_${i + 1}", "Person $i", "+15550${i + 1}00", 1_700_000_000_000L - i * 60_000L)
    }

    /** At-top prepend probe shared by the outcome cases (#837 follow-up). */
    private fun prependAtTopShows(newRecord: UnifiedCallRecord, expectedTitle: String) {
        val listState = LazyListState()
        val initialLogs = overflowLogs()
        composeRule.setContent { setContent(initialLogs, listState) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Person 0").assertIsDisplayed()
        assert(listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0)

        composeRule.setContent { setContent(listOf(newRecord) + initialLogs, listState) }
        composeRule.waitForIdle()

        composeRule.onNodeWithText(expectedTitle).assertIsDisplayed()
        assert(listState.firstVisibleItemIndex == 0) {
            "expected scroll to top, firstVisible=${listState.firstVisibleItemIndex}"
        }
    }

    @Composable
    private fun setContent(
        logs: List<UnifiedCallRecord>,
        listState: LazyListState = LazyListState()
    ) {
        MaterialTheme {
            RecentsTab(
                logs = logs,
                hasVisibleSipLogs = false,
                listState = listState,
                filter = RecentsFilter.ALL,
                selectedKeys = emptySet(),
                multiLine = false,
                onFilterChange = {},
                onToggleSelect = {},
                onSelectAll = {},
                onClearSelection = {},
                onDeleteSelected = {},
                onOpenCard = {},
                onClearSip = {}
            )
        }
    }

    @Test
    fun atTop_newCallPrepended_scrollsToTopAndNewRowVisible() {
        val listState = LazyListState()
        // Overflow-sized list: without the scroll-to-top fix the prepended
        // row lands above the viewport edge (keyed position retention).
        val initialLogs = List(20) { i ->
            record("call_${i + 1}", "Person $i", "+15550${i + 1}00", 1_700_000_000_000L - i * 60_000L)
        }
        composeRule.setContent { setContent(initialLogs, listState) }
        composeRule.waitForIdle()

        // Verify initial top row is Person 0 and list is at the very top
        composeRule.onNodeWithText("Person 0").assertIsDisplayed()
        assert(listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0)

        // Prepend a new call - simulates new incoming call
        val newLogs = listOf(
            record("call_new", "New Person", "+155599999", 1_700_000_000_000L + 60_000),
        ) + initialLogs
        composeRule.setContent { setContent(newLogs, listState) }
        composeRule.waitForIdle()

        // New row should now be visible at top (scroll happened)
        composeRule.onNodeWithText("New Person").assertIsDisplayed()
        assert(listState.firstVisibleItemIndex == 0) { "expected scroll to top, firstVisible=${listState.firstVisibleItemIndex}" }
    }

    @Test
    fun scrolledDown_newCallPrepended_preservesScrollPosition() {
        val listState = LazyListState()
        val initialLogs = List(20) { i ->
            record("call_${i + 1}", "Person $i", "+15550${i + 1}00", 1_700_000_000_000L - i * 60_000L)
        }
        composeRule.setContent { setContent(initialLogs, listState) }
        composeRule.waitForIdle()

        // Scroll deep so the first visible row is far from the top
        runBlocking {
            listState.scrollToItem(15)
        }
        composeRule.waitForIdle()

        // Verify we're scrolled down (Person 15 at top)
        composeRule.onNodeWithText("Person 15").assertIsDisplayed()
        val firstVisibleBefore = listState.firstVisibleItemIndex
        assert(firstVisibleBefore == 15) { "setup: expected firstVisible=15, was $firstVisibleBefore" }

        // Prepend a new call
        val newLogs = listOf(
            record("call_new", "New Person", "+155599999", 1_700_000_000_000L + 60_000),
        ) + initialLogs
        composeRule.setContent { setContent(newLogs, listState) }
        composeRule.waitForIdle()

        // No yank: same row stays first visible (its index shifts +1 with
        // the prepended item), and it remains displayed. A scroll-to-top
        // bug would put firstVisibleItemIndex at 0 and hide Person 15.
        assert(listState.firstVisibleItemIndex == firstVisibleBefore + 1) {
            "expected preserved position at ${firstVisibleBefore + 1}, was ${listState.firstVisibleItemIndex}"
        }
        composeRule.onNodeWithText("Person 15").assertIsDisplayed()
    }
    @Test
    fun atTop_failedOutgoingPrepended_scrollsToTopAndNewRowVisible() {
        // S20 partial-failure shape (#837 follow-up): failed outgoing (486/403)
        // records must appear at the top without swiping, same as connected.
        prependAtTopShows(
            newRecord = record(
                uniqueKey = "call_failed",
                name = "Failed Person",
                number = "+15550777",
                timestampMs = 1_700_000_000_000L + 60_000,
                direction = CallDirection.OUTGOING,
                outcome = CallOutcome.REJECTED,
                durationSec = 0L
            ),
            expectedTitle = "Failed Person"
        )
    }

    @Test
    fun atTop_missedIncomingPrepended_scrollsToTopAndNewRowVisible() {
        prependAtTopShows(
            newRecord = record(
                uniqueKey = "call_missed",
                name = "Missed Person",
                number = "+15550888",
                timestampMs = 1_700_000_000_000L + 60_000,
                direction = CallDirection.MISSED,
                outcome = CallOutcome.MISSED,
                durationSec = 0L
            ),
            expectedTitle = "Missed Person"
        )
    }

}