package org.evensteven.phone.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.evensteven.phone.sip.CallProblem
import org.evensteven.phone.sip.CallQualitySummary
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class CallQualityViewTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val quality = CallQualitySummary.decode(
        "s=60;hear=GOOD;heard=UNKNOWN;see=POOR;problems=PICTURE_FROZEN;a=opus;v=H264;enc=SRTP;" +
            "lossrx=0.5;freezes=2;frozen=9000;longest=6000;black=0",
    )!!

    @Test
    fun figuresAreOneTapDeeperAndTheReportIsShownFirst() {
        composeRule.setContent { MaterialTheme { CallQualitySection(quality) } }
        composeRule.onNodeWithTag("call_problem_picture_frozen").assertIsDisplayed()
        composeRule.onAllNodesWithTag("call_quality_figures").assertCountEquals(0)
        composeRule.onAllNodesWithTag("call_quality_score").assertCountEquals(0)
        composeRule.onNodeWithTag("call_quality_details").performClick()
        composeRule.onNodeWithTag("call_quality_figures").assertIsDisplayed()
        composeRule.onNodeWithTag("call_quality_score").assertIsDisplayed()
        composeRule.onNodeWithTag("call_quality_share").performClick()
        composeRule.onNodeWithTag("call_quality_report_text").assertIsDisplayed()
    }

    @Test
    fun theLineInTheCallIsOnlyThereWithAProblem() {
        var taps = 0
        val problem = mutableStateOf<CallProblem?>(CallProblem.NO_SOUND_RECEIVED)
        composeRule.setContent { MaterialTheme { CallProblemLine(problem.value) { taps++ } } }
        composeRule.onNodeWithTag("incall_problem_line").performClick()
        assertEquals(1, taps)
        composeRule.runOnIdle { problem.value = null }
        composeRule.onAllNodesWithTag("incall_problem_line").assertCountEquals(0)
    }
}
