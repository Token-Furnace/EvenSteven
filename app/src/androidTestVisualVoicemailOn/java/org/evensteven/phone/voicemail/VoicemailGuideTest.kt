package org.evensteven.phone.voicemail

import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.RuleChain

@RunWith(AndroidJUnit4::class)
class VoicemailGuideTest {
    private val rig = VoicemailRig()
    private val compose = createComposeRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(rig).around(compose)

    /** The guide's "Check setup again" only reads (sends no activation text) and closing returns. */
    @Test
    fun guideCheckAgainSendsNothingAndCloseReturns() {
        var closed = false
        compose.setContent {
            SetupGuideScreen(rig.voicemail, subId = -1, onClose = { closed = true })
        }
        compose.waitForIdle()
        val before = rig.state
        compose.onNodeWithTag("vvm_guide_check").performClick()
        assertEquals(before, rig.state)
        compose.onNodeWithTag("vvm_guide_close").performClick()
        assertTrue(closed)
    }
}
