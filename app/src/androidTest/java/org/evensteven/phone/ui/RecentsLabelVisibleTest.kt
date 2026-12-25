package org.evensteven.phone.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallOutcome
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/**
 * #1293: a personal label from imported history must be VISIBLE in the
 * Recents row and on the call card, and editable from the card. These are
 * rendered-UI assertions (not text-builder tests): on the pre-fix main the
 * label was computed into subtitle text nobody drew, so the row assertion
 * fails there. Synthetic records only.
 */
class RecentsLabelVisibleTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun labeledRecord(label: String? = "Workshop van") = UnifiedCallRecord(
        uniqueKey = "call_label_1",
        transportType = CallTransportType.CELLULAR,
        lineId = null,
        lineLabel = "SIM 1",
        remoteNumber = "+15550100",
        remoteName = "Alice",
        direction = CallDirection.INCOMING,
        outcome = CallOutcome.ANSWERED,
        timestampMs = 1_700_000_000_000L,
        durationSec = 32L,
        personalLabel = label,
    )

    @Test
    fun rowShowsPersonalLabel() {
        composeRule.setContent {
            MaterialTheme {
                RecentsTab(
                    logs = listOf(labeledRecord()),
                    hasVisibleSipLogs = false,
                    listState = LazyListState(),
                    previousNewestKey = mutableStateOf(null),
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
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Workshop van").assertIsDisplayed()
    }

    @Test
    fun rowWithoutLabelShowsNoLabelText() {
        composeRule.setContent {
            MaterialTheme {
                RecentsTab(
                    logs = listOf(labeledRecord(label = null)),
                    hasVisibleSipLogs = false,
                    listState = LazyListState(),
                    previousNewestKey = mutableStateOf(null),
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
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Workshop van").assertDoesNotExist()
    }

    @Test
    fun cardShowsLabelInFullAndDialogEditsIt() {
        var saved: String? = null
        composeRule.setContent {
            MaterialTheme {
                RecentsCallCardSheet(
                    record = labeledRecord(),
                    contacts = emptyList(),
                    onCallBack = {},
                    onStar = {},
                    blocked = null,
                    onSetBlocked = {},
                    onDelete = {},
                    onDismiss = {},
                    onSetLabel = { saved = it }
                )
            }
        }
        composeRule.waitForIdle()
        // Full label on the card, and the edit affordance opens the dialog.
        composeRule.onNodeWithText("Workshop van").assertIsDisplayed()
        composeRule.onNodeWithTag("recents_call_card_label_action").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("caller_label_field").assertIsDisplayed()
        composeRule.onNodeWithTag("caller_label_field").performTextReplacement("Depot gate")
        composeRule.onNodeWithTag("caller_label_save").performClick()
        composeRule.waitForIdle()
        assertEquals("Depot gate", saved)
    }

    @Test
    fun olderCallsFooterShownWhenMoreExistAndTapWidens() {
        var taps = 0
        composeRule.setContent {
            MaterialTheme {
                RecentsTab(
                    logs = listOf(labeledRecord(label = null)),
                    hasVisibleSipLogs = false,
                    listState = LazyListState(),
                    previousNewestKey = mutableStateOf(null),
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
                    hasMoreOlder = true,
                    onShowOlder = { taps++ }
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("recents_show_older").assertIsDisplayed()
        composeRule.onNodeWithTag("recents_show_older").performClick()
        composeRule.waitForIdle()
        assertEquals(1, taps)
    }

    @Test
    fun olderCallsFooterAbsentWhenWindowCoversAllRows() {
        composeRule.setContent {
            MaterialTheme {
                RecentsTab(
                    logs = listOf(labeledRecord(label = null)),
                    hasVisibleSipLogs = false,
                    listState = LazyListState(),
                    previousNewestKey = mutableStateOf(null),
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
                    hasMoreOlder = false
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("recents_show_older").assertDoesNotExist()
    }
}
