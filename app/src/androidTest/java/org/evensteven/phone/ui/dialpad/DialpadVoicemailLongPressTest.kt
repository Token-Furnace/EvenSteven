package org.evensteven.phone.ui.dialpad

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.routing.EmergencyNumberDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Issue #1461 acceptance 2: long press on `1` reaches the production voicemail
 * callback once; a tap still types `1`.
 */
@RunWith(AndroidJUnit4::class)
class DialpadVoicemailLongPressTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private val simId = CallLineId.Sim("com.android.phone", "c", "sim_sub_1", 0)
    private val voicemailCalls = mutableListOf<Triple<String, CallLineId, String>>()

    private fun sheet() {
        voicemailCalls.clear()
        composeTestRule.setContent {
            MaterialTheme {
                Surface {
                    DialpadSheet(
                        lines = AvailableLinesSnapshot(
                            sims = listOf(
                                SimLineDescriptor(
                                    id = simId,
                                    slotIndex = 0,
                                    systemLabel = "Carrier A"
                                )
                            ),
                            sips = emptyList()
                        ),
                        selectedLineId = simId,
                        forceEmergencyViaSim = false,
                        emergencyDetector = EmergencyNumberDetector { false },
                        contacts = emptyList(),
                        onSelectLine = {},
                        onCall = { _, _, _, _ -> },
                        onDismiss = {},
                        onVoicemail = { number, lineId, displayName ->
                            voicemailCalls += Triple(number, lineId, displayName)
                        }
                    )
                }
            }
        }
    }

    @Test
    fun longPressOne_emptyField_reachesProductionVoicemailCallbackOnce() {
        sheet()
        composeTestRule.onNodeWithTag("dialpad_key_1").performTouchInput { longClick() }
        assertEquals(
            "long-pressing dialpad_key_1 must reach the voicemail callback exactly once",
            1,
            voicemailCalls.size
        )
        val (number, lineId, displayName) = voicemailCalls.first()
        assertEquals("voicemail:", number)
        assertEquals(simId, lineId)
        assertEquals("", displayName)
    }

    @Test
    fun tapOne_stillTypesOne_andLongPressThenChangesNothing() {
        sheet()
        composeTestRule.onNodeWithTag("dialpad_key_1").performClick()
        composeTestRule.onNodeWithTag("dialpad_number_display").assertTextEquals("1")
        composeTestRule.onNodeWithTag("dialpad_key_1").performTouchInput { longClick() }
        assertTrue(
            "a long press on a non-empty field must not call voicemail",
            voicemailCalls.isEmpty()
        )
    }
}
