package org.evensteven.phone.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.evensteven.phone.data.SimStatus
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * #1517 More info exactness (androidTest, Compose): the approved banner for a
 * working SIM that Android refuses to read while EvenSteven is not the default
 * dialer carries [Set default] and [More info]; tapping More info shows the
 * Android error exactly as returned (title "More info", Close/back dismiss),
 * never a fallback. With no genuine error (null/blank) there is no More info and
 * no empty dialog; an unrelated metadata failure stays out of the role banner.
 */
@RunWith(AndroidJUnit4::class)
class SimMoreInfoDialogTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val refusal = "SecurityException: SIM read refused by TelecomManager"
    private val banner = "SIM not shown. EvenSteven is not the default phone app"

    private fun header(
        discoveryError: String?,
        androidRefusedRead: Boolean,
        isDefaultDialer: Boolean,
        onSetDefault: () -> Unit = {},
    ) {
        composeRule.setContent {
            MaterialTheme {
                Surface {
                    SimSectionHeader(
                        status = SimStatus.RESTRICTED,
                        hasLines = false,
                        discoveryError = discoveryError,
                        androidRefusedRead = androidRefusedRead,
                        isDefaultDialer = isDefaultDialer,
                        onAllowAccess = {},
                        onSetDefaultDialer = onSetDefault,
                    )
                }
            }
        }
    }

    @Test
    fun defaultDialerRequired_showsSetDefaultAndMoreInfo_andDialogShowsExactError() {
        var setDefaultClicks = 0
        header(refusal, androidRefusedRead = true, isDefaultDialer = false) { setDefaultClicks++ }

        composeRule.onNodeWithText(banner).assertIsDisplayed()
        composeRule.onNodeWithText("Set default").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_sim_set_default").assertIsDisplayed()
        composeRule.onNodeWithTag("sim_more_info_button").assertIsDisplayed()
        composeRule.onNodeWithText(refusal).assertDoesNotExist()

        composeRule.onNodeWithTag("sim_more_info_button").performClick()
        composeRule.waitForIdle()
        // Dialog title is the approved label; body is the Android error verbatim.
        composeRule.onNodeWithTag("sim_more_info_dialog_title").assertIsDisplayed()
        composeRule.onNodeWithTag("sim_more_info_dialog_text").assertIsDisplayed()
        composeRule.onNodeWithText(refusal).assertIsDisplayed()
        composeRule.onNodeWithText("Close").assertIsDisplayed()

        composeRule.onNodeWithText("Close").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sim_more_info_dialog_text").assertDoesNotExist()
        composeRule.onNodeWithTag("sim_more_info_button").assertIsDisplayed()
    }

    @Test
    fun roleRefusalWithoutError_textShowsBanner_withoutMoreInfoAndWithoutEmptyDialog() {
        header(null, androidRefusedRead = true, isDefaultDialer = false)
        composeRule.onNodeWithText(banner).assertIsDisplayed()
        composeRule.onNodeWithText("Set default").assertIsDisplayed()
        composeRule.onNodeWithText("More info").assertDoesNotExist()
        composeRule.onNodeWithTag("sim_more_info_dialog_text").assertDoesNotExist()
        composeRule.onNodeWithText("SIM lines temporarily unavailable").assertDoesNotExist()
        composeRule.onNodeWithText("Close").assertDoesNotExist()
    }

    @Test
    fun nullOrBlankError_hasMoreInfoAbsent_andNoEmptyDialog() {
        for (error in listOf<String?>(null, "", "   ")) {
            header(error, androidRefusedRead = true, isDefaultDialer = false)
            composeRule.onNodeWithText(banner).assertIsDisplayed()
            composeRule.onNodeWithText("Set default").assertIsDisplayed()
            composeRule.onNodeWithText("More info").assertDoesNotExist()
            composeRule.onNodeWithText("Close").assertDoesNotExist()
        }
    }

    @Test
    fun stillRefusedWhileHoldingRole_showsUnavailableWithoutSetDefault_butMoreInfoShowsExactError() {
        header(refusal, androidRefusedRead = true, isDefaultDialer = true)
        composeRule.onNodeWithText("SIM lines temporarily unavailable").assertIsDisplayed()
        composeRule.onNodeWithText("Set default").assertDoesNotExist()
        composeRule.onNodeWithTag("sim_more_info_button").assertIsDisplayed()

        composeRule.onNodeWithTag("sim_more_info_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sim_more_info_dialog_text").assertIsDisplayed()
        composeRule.onNodeWithText(refusal).assertIsDisplayed()
        composeRule.onNodeWithText("Close").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sim_more_info_dialog_text").assertDoesNotExist()
    }

    @Test
    fun unrelatedMetadataFailure_noBanner_showsGenericEmptyState_noMoreInfo() {
        header("metadata glitch", androidRefusedRead = false, isDefaultDialer = false)
        composeRule.onNodeWithText(banner).assertDoesNotExist()
        // Prior behavior kept: the generic empty state, no role banner, no More info.
        composeRule.onNodeWithText("SIM lines temporarily unavailable").assertIsDisplayed()
        composeRule.onNodeWithTag("sim_more_info_button").assertDoesNotExist()
        composeRule.onNodeWithText("Close").assertDoesNotExist()
    }

    @Test
    fun setDefaultButton_actionFiresOnce() {
        var clicks = 0
        header(refusal, androidRefusedRead = true, isDefaultDialer = false) { clicks++ }
        composeRule.onNodeWithText("Set default").performClick()
        composeRule.waitForIdle()
        assertEquals(1, clicks)
    }
}