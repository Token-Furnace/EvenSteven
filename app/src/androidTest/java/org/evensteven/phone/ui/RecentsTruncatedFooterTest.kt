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
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.R
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallOutcome
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Rule
import org.junit.Test
import java.text.NumberFormat

/**
 * #1296: the truncation footer row is present exactly when RecentsTab is told
 * the history hit its cap, and absent otherwise. androidTest: compiles here,
 * executes on an emulator (CI); the host-side wiring pins live in
 * RecentsCapTruncation1296Test.
 */
class RecentsTruncatedFooterTest {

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

    private fun logs() = List(3) { i -> record(i + 1) }

    @Composable
    private fun recentsContent(
        logsState: MutableState<List<UnifiedCallRecord>>,
        listState: LazyListState,
        truncated: Boolean,
        truncatedCap: Int
    ) {
        MaterialTheme {
            RecentsTab(
                logs = logsState.value,
                hasVisibleSipLogs = true,
                listState = listState,
                previousNewestKey = remember { mutableStateOf(null) },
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
                truncated = truncated,
                truncatedCap = truncatedCap
            )
        }
    }

    private fun footerText(cap: Int): String {
        val grouped = NumberFormat.getIntegerInstance().format(cap)
        return InstrumentationRegistry.getInstrumentation().targetContext.getString(
            R.string.recents_truncated_footer, grouped
        )
    }

    @Test
    fun footerRowIsDisplayedWhenTruncated() {
        composeRule.setContent {
            recentsContent(mutableStateOf(logs()), LazyListState(), truncated = true, truncatedCap = 2000)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(footerText(2000)).assertIsDisplayed()
    }

    @Test
    fun footerRowIsAbsentWhenNotTruncated() {
        composeRule.setContent {
            recentsContent(mutableStateOf(logs()), LazyListState(), truncated = false, truncatedCap = 2000)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(footerText(2000)).assertDoesNotExist()
    }

    @Test
    fun footerRowInterpolatesTheCapItWasGiven() {
        composeRule.setContent {
            recentsContent(mutableStateOf(logs()), LazyListState(), truncated = true, truncatedCap = 2000)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(footerText(2000)).assertIsDisplayed()
        composeRule.onNodeWithText(footerText(1999)).assertDoesNotExist()
    }
}
