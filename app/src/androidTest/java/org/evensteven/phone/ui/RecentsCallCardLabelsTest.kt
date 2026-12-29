package org.evensteven.phone.ui

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.R
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallOutcome
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * #1383/#1400: RecentsCallCardSheet card action labels must render COMPLETE.
 * Completeness is actual layout completeness per label: each label node's
 * TextLayoutResult (via SemanticsActions.GetTextLayoutResult) must report
 * !hasVisualOverflow (no glyphs clipped or ellipsized), not a width or height
 * proxy. Checked at default font, 200% LTR/RTL, and 1.30x with the Finnish
 * long word ("Lisää suosikkeihin" -> "suosikkeihin").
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
                availableLines = AvailableLinesSnapshot(emptyList(), emptyList()),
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

    /** Context whose resources resolve values-fi (Finnish long label words). */
    private fun finnishContext(): Context {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val config = Configuration(base.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("fi"))
        }
        return base.createConfigurationContext(config)
    }

    /**
     * Captures the label node's TextLayoutResult through its
     * SemanticsActions.GetTextLayoutResult semantics action and asserts the
     * label is complete: no visual overflow (nothing clipped or ellipsized).
     */
    private fun assertLabelComplete(text: String) {
        val node = composeRule.onNodeWithText(text).fetchSemanticsNode()
        val captured = mutableListOf<TextLayoutResult>()
        val action = node.config[SemanticsActions.GetTextLayoutResult].action
        if (action == null) error("label node has no GetTextLayoutResult action: $text")
        action(captured)
        check(captured.isNotEmpty()) { "GetTextLayoutResult produced no layout for: $text" }
        val layout = captured.first()
        assertTrue(
            "label '$text' has visual overflow (clipped or ellipsized); lineCount=${layout.lineCount}",
            !layout.hasVisualOverflow
        )
    }

    /** The label must be inside the visible viewport; scrolls the card sheet if needed. */
    private fun assertLabelVisible(text: String) {
        composeRule.onNodeWithText(text)
            .performScrollTo()
            .assertIsDisplayed()
    }

    private fun assertAllFourLabelsComplete(labels: List<String>) {
        labels.forEach { label ->
            assertLabelVisible(label)
            assertLabelComplete(label)
        }
    }

    private val englishLabels: List<String>
        get() = listOf(
            stringResource(R.string.call_back),
            stringResource(R.string.contact_action_sms),
            stringResource(R.string.contact_action_copy),
            stringResource(R.string.add_to_favorites)
        )

    // ------------------------------------------------------------------
    // default font (100%), LTR
    // ------------------------------------------------------------------

    @Test
    fun defaultFontCardActionLabelsComplete() {
        composeRule.setContent {
            recentsContent()
        }
        composeRule.waitForIdle()
        assertAllFourLabelsComplete(englishLabels)
    }

    // ------------------------------------------------------------------
    // 200% font, LTR and RTL
    // ------------------------------------------------------------------

    private fun largeFontContent(layoutDirection: LayoutDirection) {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(
                    density = LocalDensity.current.density,
                    fontScale = 2.0f
                ),
                LocalLayoutDirection provides layoutDirection
            ) {
                recentsContent()
            }
        }
        composeRule.waitForIdle()
        assertAllFourLabelsComplete(englishLabels)
    }

    @Test
    fun largeFont200LtrCardActionLabelsComplete() {
        largeFontContent(LayoutDirection.Ltr)
    }

    @Test
    fun largeFont200RtlCardActionLabelsComplete() {
        largeFontContent(LayoutDirection.Rtl)
    }

    // ------------------------------------------------------------------
    // 1.30x font exactly, Finnish locale: "Lisää suosikkeihin" has the long
    // word "suosikkeihin" (~87.6dp at 14.3sp) that overflows a fixed 62.dp
    // column; the adaptive column must still render it complete.
    // ------------------------------------------------------------------

    @Test
    fun font130FinnishLongWordLabelsComplete() {
        val fiContext = finnishContext()
        val labels = listOf(
            fiContext.getString(R.string.call_back),
            fiContext.getString(R.string.contact_action_sms),
            fiContext.getString(R.string.contact_action_copy),
            fiContext.getString(R.string.add_to_favorites)
        )
        composeRule.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(
                    density = LocalDensity.current.density,
                    fontScale = 1.3f
                ),
                LocalContext provides fiContext,
                LocalResources provides fiContext.resources
            ) {
                recentsContent()
            }
        }
        composeRule.waitForIdle()
        assertAllFourLabelsComplete(labels)
    }
}
