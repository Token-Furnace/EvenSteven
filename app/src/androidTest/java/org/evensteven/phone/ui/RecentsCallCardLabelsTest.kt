package org.evensteven.phone.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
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
 * #1383: RecentsCallCardSheet label clipping fix verification.
 * Checks that "Add to favorites" label wraps to 2 lines (not ellipsized to 1),
 * by comparing its boundsInRoot height against the "Copy" label height.
 * On current (unfixed) code both labels have ~same height (ellipsized to 1 line).
 * After fix, fav label height should be notably taller (wraps to 2 centered lines).
 */
class RecentsCallCardLabelsTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun record() = UnifiedCallRecord(
        uniqueKey = "call_1383_test",
        transportType = CallTransportType.SIP,
        lineId = null,
        lineLabel = "PBX",
        remoteNumber = "+15550100",
        remoteName = "Alice Example",
        direction = CallDirection.INCOMING,
        outcome = CallOutcome.ANSWERED,
        timestampMs = 1_700_000_000_000L,
        durationSec = 0L
    )

    @Composable
    private fun recentsContent() {
        MaterialTheme {
            RecentsCallCardSheet(
                record = record(),
                contacts = emptyList(),
                onCallBack = {},
                onStar = {},
                blocked = null,
                onSetBlocked = {},
                onDelete = {},
                onDismiss = {},
                onViewTranscript = null
            )
        }
    }

    private fun stringResource(id: Int): String =
        InstrumentationRegistry.getInstrumentation().targetContext.getString(id)

    /**
     * Returns the bottom y-coordinate of a semantics node's boundsInRoot.
     * Shorter bottom = higher up (taller text that pushes down).
     * We use height = bottom - top to compare relative heights.
     */
    private fun nodeHeight(node: Rect): Float = node.bottom - node.top

    /** Performs a left swipe on the horizontal chip row. */
    private fun favHeightExceedsCopyHeightByFactor(factor: Float): Boolean {
        // Find "Add to favorites" label node
        val favNode = composeRule.onNodeWithText(stringResource(R.string.add_to_favorites))
        favNode.assertExists()
        val favBounds = favNode.fetchSemanticsNode().boundsInRoot

        // Find "Copy" label node (from the same card)
        val copyNode = composeRule.onNodeWithText(stringResource(R.string.contact_action_copy))
        copyNode.assertExists()
        val copyBounds = copyNode.fetchSemanticsNode().boundsInRoot

        val favHeight = nodeHeight(favBounds)
        val copyHeight = nodeHeight(copyBounds)

        // fav label should be at least 'factor' times taller than copy label
        // (when ellipsized to 1 line, heights are nearly equal; when wrapping to 2 lines,
        // fav is significantly taller)
        return favHeight > copyHeight * factor
    }

    @Test
    fun addToFavoritesLabelWrapsToTwoLines() {
        composeRule.setContent {
            recentsContent()
        }
        composeRule.waitForIdle()

        // After fix: fav label height should be > 1.5x copy label height
        // Before fix: fav height ≈ copy height (both ellipsized to ~1 line)
        assertTrue(
            "Add to favorites label should wrap to 2 lines (height > 1.5x copy label height)",
            favHeightExceedsCopyHeightByFactor(1.5f)
        )
    }
}
