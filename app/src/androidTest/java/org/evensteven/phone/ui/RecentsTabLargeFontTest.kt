package org.evensteven.phone.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.R
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallOutcome
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Large-font measurement for RecentsTab chip row at fontScale 2.0.
 * Tests both compact (300.dp) and wide (360.dp) host widths.
 * Verifies SIP chip and "Clear SIP logs" button bounds are disjoint
 * before and after horizontal swipe of the chip row.
 *
 * On the OLD wide-branch layout this bounds assertion is the reproduction
 * (Clear SIP TextButton drawn over the SIP chip at fontScale 2.0/360dp).
 * Instrumented execution is lead/emulator-run, not run by this subagent.
 */
class RecentsTabLargeFontTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun record(i: Int) = UnifiedCallRecord(
        uniqueKey = "call_$i",
        transportType = CallTransportType.SIP,
        lineId = null,
        lineLabel = "PBX",
        remoteNumber = "+15550100",
        remoteName = "Person $i",
        direction = CallDirection.INCOMING,
        outcome = CallOutcome.UNKNOWN,
        timestampMs = 1_700_000_000_000L - i * 60_000L,
        durationSec = 0L
    )

    private fun logs() = listOf(record(1))

    @Composable
    private fun recentsContent(
        hostWidth: Double,
        filter: RecentsFilter = RecentsFilter.ALL,
        truncated: Boolean = false
    ) {
        Box(Modifier.width(hostWidth.dp)) {
            MaterialTheme {
                RecentsTab(
                    logs = logs(),
                    hasVisibleSipLogs = true,
                    listState = rememberLazyListState(),
                    previousNewestKey = remember { mutableStateOf(null) },
                    filter = filter,
                    selectedKeys = emptySet(),
                    multiLine = false,
                    onFilterChange = {},
                    onToggleSelect = {},
                    onSelectAll = {},
                    onClearSelection = {},
                    onDeleteSelected = {},
                    onOpenCard = {},
                    onClearSip = {},
                    truncated = truncated,
                    truncatedCap = 2000
                )
            }
        }
    }

    private fun stringResource(id: Int): String =
        InstrumentationRegistry.getInstrumentation().targetContext.getString(id)

    /**
     * Checks that two semantics nodes have disjoint x-ranges in boundsInRoot.
     * Returns true if the x-ranges do NOT overlap (i.e. they are disjoint).
     */
    private fun areBoundsDisjoint(node1: Rect, node2: Rect): Boolean {
        // X-ranges are [left, right]; disjoint if one is entirely left of the other
        return node1.right <= node2.left || node2.right <= node1.left
    }

    /** Performs a left swipe on the horizontal chip row. */
    private fun swipeChipRow() {
        val chipRow = composeRule.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange)
        )
        chipRow.performTouchInput {
            swipeLeft()
        }
    }

    @Test
    fun compactWidth300dpSipChipAndClearSipBoundsDisjointBeforeSwipeClearReachableAfterSwipe() {
        composeRule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(
                density = LocalDensity.current.density,
                fontScale = 2.0f
            )) {
                recentsContent(hostWidth = 300.0)
            }
        }
        composeRule.waitForIdle()

        // Find SIP chip label
        val sipChip = composeRule.onNodeWithText(stringResource(R.string.filter_sip))
        sipChip.assertExists()

        // Find Clear SIP logs text
        val clearSip = composeRule.onNodeWithText(stringResource(R.string.clear_sip_logs))
        clearSip.assertExists()

        // Fetch semantics nodes and check bounds are disjoint before swipe
        val sipBounds = sipChip.fetchSemanticsNode().boundsInRoot
        val clearBounds = clearSip.fetchSemanticsNode().boundsInRoot

        // Before swipe: assert disjoint x-ranges (no overlap)
        assertTrue(
            "SIP chip and Clear SIP logs overlap at 300dp before swipe",
            areBoundsDisjoint(sipBounds, clearBounds)
        )

        // Perform horizontal swipe on the chip row
        swipeChipRow()
        composeRule.waitForIdle()

        // After swipe: Clear must be on screen and still disjoint from the SIP chip
        clearSip.assertIsDisplayed()

        val clearBoundsAfter = clearSip.fetchSemanticsNode().boundsInRoot
        val sipBoundsAfter = sipChip.fetchSemanticsNode().boundsInRoot

        assertTrue(
            "SIP chip and Clear SIP logs overlap at 300dp after swipe",
            areBoundsDisjoint(sipBoundsAfter, clearBoundsAfter)
        )
    }

    @Test
    fun wideWidth360dpSipChipAndClearSipBoundsDisjointBeforeSwipeClearReachableAfterSwipe() {
        composeRule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(
                density = LocalDensity.current.density,
                fontScale = 2.0f
            )) {
                recentsContent(hostWidth = 360.0)
            }
        }
        composeRule.waitForIdle()

        // Find SIP chip label
        val sipChip = composeRule.onNodeWithText(stringResource(R.string.filter_sip))
        sipChip.assertExists()

        // Find Clear SIP logs text
        val clearSip = composeRule.onNodeWithText(stringResource(R.string.clear_sip_logs))
        clearSip.assertExists()

        // Fetch semantics nodes and check bounds are disjoint before swipe
        val sipBounds = sipChip.fetchSemanticsNode().boundsInRoot
        val clearBounds = clearSip.fetchSemanticsNode().boundsInRoot

        // Before swipe: assert disjoint x-ranges (no overlap)
        // On the OLD wide-branch layout this bounds assertion is the reproduction
        // (Clear SIP TextButton drawn over the SIP chip at fontScale 2.0/360dp)
        assertTrue(
            "SIP chip and Clear SIP logs overlap at 360dp before swipe",
            areBoundsDisjoint(sipBounds, clearBounds)
        )

        // Perform horizontal swipe on the chip row
        swipeChipRow()
        composeRule.waitForIdle()

        // After swipe: Clear must be on screen and still disjoint from the SIP chip
        clearSip.assertIsDisplayed()

        val clearBoundsAfter = clearSip.fetchSemanticsNode().boundsInRoot
        val sipBoundsAfter = sipChip.fetchSemanticsNode().boundsInRoot

        assertTrue(
            "SIP chip and Clear SIP logs overlap at 360dp after swipe",
            areBoundsDisjoint(sipBoundsAfter, clearBoundsAfter)
        )
    }
}
