package org.evensteven.phone.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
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
 * - At top (index 0, offset 0): the new row becomes visible (scroll to top) —
 *   for connected, failed-outgoing, and missed-incoming records alike.
 * - Scrolled down (index >= 1): scroll position is preserved, new row not forced into view.
 *
 * One setContent per test (compose-test rule); prepends are driven by
 * mutating the logs state. androidTest only: compiles here, executes on an
 * emulator (s20-coord S20 retest owns the device proof for #837).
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

    private fun overflowLogs(): List<UnifiedCallRecord> = List(60) { i ->
        record("call_${i + 1}", "Person $i", "+15550${i + 1}00", 1_700_000_000_000L - i * 60_000L)
    }

    @Composable
    private fun recentsContent(
        logsState: MutableState<List<UnifiedCallRecord>>,
        listState: LazyListState,
        previousNewestKey: MutableState<String?> = remember { mutableStateOf(null) }
    ) {
        MaterialTheme {
            RecentsTab(
                logs = logsState.value,
                hasVisibleSipLogs = false,
                listState = listState,
                previousNewestKey = previousNewestKey,
                filter = RecentsFilter.ALL,
                selectedKeys = emptySet(),
                multiLine = false,
                onFilterChange = {},
                onToggleSelect = {},
                onSelectAll = {},
                onClearSelection = {},
                onDeleteSelected = {},
                onOpenCard = {},
                onClearSip = {},
                truncated = false,
                truncatedCap = 2000
            )
        }
    }

    /** At-top prepend probe shared by the outcome cases (#837 follow-up). */
    private fun prependAtTopShows(newRecord: UnifiedCallRecord, expectedTitle: String) {
        val listState = LazyListState()
        val initialLogs = overflowLogs()
        val logsState = mutableStateOf(initialLogs)
        composeRule.setContent { recentsContent(logsState, listState) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Person 0").assertIsDisplayed()
        assert(listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0)

        composeRule.runOnIdle { logsState.value = listOf(newRecord) + initialLogs }
        composeRule.waitForIdle()

        composeRule.onNodeWithText(expectedTitle).assertIsDisplayed()
        assert(listState.firstVisibleItemIndex == 0) {
            "expected scroll to top, firstVisible=${listState.firstVisibleItemIndex}"
        }
    }

    @Test
    fun atTop_newCallPrepended_scrollsToTopAndNewRowVisible() {
        prependAtTopShows(
            newRecord = record("call_new", "New Person", "+155599999", 1_700_000_000_000L + 60_000),
            expectedTitle = "New Person"
        )
    }

    @Test
    fun atTop_failedOutgoingPrepended_scrollsToTopAndNewRowVisible() {
        // S20 partial-failure shape (#837 follow-up): failed outgoing (486/403)
        // records must appear at the top without swiping, same as connected.
        // Fixture mirrors main's SIP failed representation (OUTGOING + UNKNOWN
        // outcome; REJECTED pairs with REJECTED direction in production).
        prependAtTopShows(
            newRecord = record(
                uniqueKey = "call_failed",
                name = "Failed Person",
                number = "+15550777",
                timestampMs = 1_700_000_000_000L + 60_000,
                direction = CallDirection.OUTGOING,
                outcome = CallOutcome.UNKNOWN,
                durationSec = 0L
            ),
            expectedTitle = "Failed Person"
        )
    }

    @Test
    fun atTop_missedIncomingPrepended_scrollsToTopAndNewRowVisible() {
        // Production missed representation (cellular): MISSED direction + MISSED outcome.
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

    @Test
    fun scrolledDown_newCallPrepended_preservesScrollPosition() {
        val listState = LazyListState()
        val initialLogs = overflowLogs()
        val logsState = mutableStateOf(initialLogs)
        composeRule.setContent { recentsContent(logsState, listState) }
        composeRule.waitForIdle()

        // Scroll deep so the first visible row is far from the top
        // On the UI thread: scrolling from the test thread can collide with a measure pass.
        composeRule.runOnIdle { listState.requestScrollToItem(15) }
        composeRule.waitForIdle()

        // Verify we're scrolled down (Person 15 at top)
        composeRule.onNodeWithText("Person 15").assertIsDisplayed()
        val firstVisibleBefore = listState.firstVisibleItemIndex
        assert(firstVisibleBefore == 15) { "setup: expected firstVisible=15, was $firstVisibleBefore" }

        // Prepend a new call via state (no second setContent)
        val newLogs = listOf(
            record("call_new", "New Person", "+155599999", 1_700_000_000_000L + 60_000),
        ) + initialLogs
        composeRule.runOnIdle { logsState.value = newLogs }
        composeRule.waitForIdle()

        // No yank: same row stays first visible (its index shifts +1 with
        // the prepended item), and it remains displayed. A scroll-to-top
        // bug would put firstVisibleItemIndex at 0 and hide Person 15.
        assert(listState.firstVisibleItemIndex == firstVisibleBefore + 1) {
            "expected preserved position at ${firstVisibleBefore + 1}, was ${listState.firstVisibleItemIndex}"
        }
        composeRule.onNodeWithText("Person 15").assertIsDisplayed()
    }

    /**
     * Tab switch as MainActivity does it: RecentsTab leaves composition while the
     * list state and the previous newest key stay with the host. Returns the list
     * state after a call arrived on the other tab and the user came back.
     */
    private fun callArrivesOnOtherTab(scrollTo: Int): LazyListState {
        val listState = LazyListState()
        val initialLogs = overflowLogs()
        val logsState = mutableStateOf(initialLogs)
        val onRecents = mutableStateOf(true)
        composeRule.setContent {
            val previousNewestKey = remember { mutableStateOf<String?>(null) }
            if (onRecents.value) recentsContent(logsState, listState, previousNewestKey)
        }
        composeRule.waitForIdle()
        if (scrollTo > 0) {
            composeRule.runOnIdle { listState.requestScrollToItem(scrollTo) }
            composeRule.waitForIdle()
        }

        composeRule.runOnIdle { onRecents.value = false }
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            logsState.value = listOf(
                record("call_new", "New Person", "+155599999", 1_700_000_000_000L + 60_000)
            ) + initialLogs
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { onRecents.value = true }
        composeRule.waitForIdle()
        return listState
    }

    @Test
    fun atTop_callArrivesOnOtherTab_newRowVisibleOnReturn() {
        val listState = callArrivesOnOtherTab(scrollTo = 0)

        composeRule.onNodeWithText("New Person").assertIsDisplayed()
        assert(listState.firstVisibleItemIndex == 0) {
            "expected new row at top, firstVisible=${listState.firstVisibleItemIndex}"
        }
    }

    @Test
    fun scrolledDown_callArrivesOnOtherTab_preservesScrollPosition() {
        val listState = callArrivesOnOtherTab(scrollTo = 15)

        composeRule.onNodeWithText("Person 15").assertIsDisplayed()
        assert(listState.firstVisibleItemIndex == 16) {
            "expected preserved position at 16, was ${listState.firstVisibleItemIndex}"
        }
    }
}
