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
import org.evensteven.phone.model.AvailableLinesSnapshot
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
                    onClearSip = {},
                    truncated = false,
                    truncatedCap = 2000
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
                    onClearSip = {},
                    truncated = false,
                    truncatedCap = 2000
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
                    availableLines = AvailableLinesSnapshot(emptyList(), emptyList()),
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

    /**
     * #1399 regression: the open card shows the label the user just wrote from
     * the dialog at once. The record is deliberately kept stale (the issue's
     * "keeps the record it was opened with"): the host write is recorded but the
     * published record is not swapped in, so only the card's own pending write
     * can show the new label.
     */
    @Test
    fun cardShowsNewLabelImmediatelyAfterAdd() {
        val writes = mutableListOf<String>()
        composeRule.setContent {
            MaterialTheme {
                RecentsCallCardSheet(
                    record = labeledRecord(), // stale: no label
                    contacts = emptyList(),
                    availableLines = AvailableLinesSnapshot(emptyList(), emptyList()),
                    onCallBack = {},
                    onStar = {},
                    blocked = null,
                    onSetBlocked = {},
                    onDelete = {},
                    onDismiss = {},
                    onSetLabel = { label -> writes += label }
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("recents_call_card_label_action").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("caller_label_field").performTextReplacement("Depot gate")
        composeRule.onNodeWithTag("caller_label_save").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("Depot gate"), writes)
        composeRule.onNodeWithText("Depot gate").assertIsDisplayed()
        composeRule.onNodeWithText("Workshop van").assertDoesNotExist()
    }

    @Test
    fun cardShowsEditedLabelImmediatelyAfterEdit() {
        val writes = mutableListOf<String>()
        composeRule.setContent {
            MaterialTheme {
                RecentsCallCardSheet(
                    record = labeledRecord(), // stale: still "Workshop van"
                    contacts = emptyList(),
                    availableLines = AvailableLinesSnapshot(emptyList(), emptyList()),
                    onCallBack = {},
                    onStar = {},
                    blocked = null,
                    onSetBlocked = {},
                    onDelete = {},
                    onDismiss = {},
                    onSetLabel = { label -> writes += label }
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("recents_call_card_label_action").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("caller_label_field").performTextReplacement("Depot gate")
        composeRule.onNodeWithTag("caller_label_save").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("Depot gate"), writes)
        composeRule.onNodeWithText("Depot gate").assertIsDisplayed()
        composeRule.onNodeWithText("Workshop van").assertDoesNotExist()
    }

    @Test
    fun cardShowsNoLabelImmediatelyAfterRemove() {
        val writes = mutableListOf<String>()
        composeRule.setContent {
            MaterialTheme {
                RecentsCallCardSheet(
                    record = labeledRecord(), // stale: still "Workshop van"
                    contacts = emptyList(),
                    availableLines = AvailableLinesSnapshot(emptyList(), emptyList()),
                    onCallBack = {},
                    onStar = {},
                    blocked = null,
                    onSetBlocked = {},
                    onDelete = {},
                    onDismiss = {},
                    onSetLabel = { label -> writes += label }
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("recents_call_card_label_action").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("caller_label_remove").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(""), writes)
        composeRule.onNodeWithText("Workshop van").assertDoesNotExist()
        // The add affordance is back on the card.
        composeRule.onNodeWithTag("recents_call_card_label_action").assertIsDisplayed()
    }

    /**
     * #1399: once the republished record arrives (the host applies the write to
     * the list), the card shows the published value - and after remove, no label.
     */
    @Test
    fun cardShowsPublishedLabelAfterRepublish() {
        var published = labeledRecord()
        composeRule.setContent {
            MaterialTheme {
                RecentsCallCardSheet(
                    record = published,
                    contacts = emptyList(),
                    availableLines = AvailableLinesSnapshot(emptyList(), emptyList()),
                    onCallBack = {},
                    onStar = {},
                    blocked = null,
                    onSetBlocked = {},
                    onDelete = {},
                    onDismiss = {},
                    onSetLabel = { label ->
                        published = if (label.isEmpty()) labeledRecord().copy(personalLabel = null)
                        else labeledRecord().copy(personalLabel = label)
                    }
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("recents_call_card_label_action").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("caller_label_field").performTextReplacement("Depot gate")
        composeRule.onNodeWithTag("caller_label_save").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Depot gate").assertIsDisplayed()
        composeRule.onNodeWithText("Workshop van").assertDoesNotExist()

        composeRule.onNodeWithTag("recents_call_card_label_action").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("caller_label_remove").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Workshop van").assertDoesNotExist()
        composeRule.onNodeWithText("Depot gate").assertDoesNotExist()
    }

    @Test
    fun labelDialogRemoveAndCancelBehave() {
        var removed = 0
        var dismissed = 0
        composeRule.setContent {
            MaterialTheme {
                RecentsCallCardSheet(
                    record = labeledRecord(),
                    contacts = emptyList(),
                    availableLines = AvailableLinesSnapshot(emptyList(), emptyList()),
                    onCallBack = {},
                    onStar = {},
                    blocked = null,
                    onSetBlocked = {},
                    onDelete = {},
                    onDismiss = { dismissed++ },
                    onSetLabel = { label -> if (label.isEmpty()) removed++ }
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("recents_call_card_label_action").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("caller_label_remove").performClick()
        composeRule.waitForIdle()
        assertEquals(1, removed)
        composeRule.onNodeWithTag("recents_call_card_label_action").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("caller_label_cancel").performClick()
        composeRule.waitForIdle()
        // #1399 corrected expectation: Cancel closes only the dialog; the open
        // card must stay open (issue: card keeps old label while open), so the
        // outer sheet's onDismiss is never invoked by Cancel.
        composeRule.onNodeWithTag("caller_label_field").assertDoesNotExist()
        composeRule.onNodeWithTag("recents_call_card_label_action").assertIsDisplayed()
        assertEquals(0, dismissed)
        // Cancel added no writes: remove count still exactly the one Remove click.
        assertEquals(1, removed)
        // Cancel did not resurrect the stale label on the still-open card.
        composeRule.onNodeWithText("Workshop van").assertDoesNotExist()
    }
}
