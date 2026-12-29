package org.evensteven.phone.voicemail

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.evensteven.phone.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith

/**
 * The setup help never sends a text, and confirming sends exactly one, on the SIM that was chosen
 * (#1621). The real screen, driven like a person does; [FakeLine] counts the texts.
 */
@RunWith(AndroidJUnit4::class)
class VoicemailSetupHelpTest {
    private val rig = VoicemailRig()
    private val compose = createEmptyComposeRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(rig).around(compose)

    private var activity: ActivityScenario<VoicemailActivity>? = null

    private fun carrier(number: String) = VoicemailCarrier(number, "Activate:$number", "Deactivate:$number")
    private val a = 71 to carrier("5550101")
    private val b = 72 to carrier("5550102")
    private val activationOnB = SentText(72, "5550102", "Activate:5550102")

    @Before
    fun twoSims() {
        rig.line.simList = listOf(a, b)
        rig.line.dialer = true
        rig.line.samsung = SamsungVoicemailState.INSTALLED
    }

    @After
    fun close() {
        activity?.close()
    }

    private fun open() {
        activity = ActivityScenario.launch(VoicemailActivity::class.java)
        compose.waitForIdle()
    }

    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun count(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size
    private fun tap(tag: String) {
        node(tag).performClick()
        compose.waitForIdle()
    }
    private fun openHelp() {
        tap("vvm_setup_guide")
        node("vvm_guide_state").assertIsDisplayed()
    }
    private fun systemBack() {
        rig.shell("input keyevent 4")
        compose.waitUntil(10_000) { count("vvm_guide_state") == 0 }
    }
    private fun sent() = rig.line.sent.toList()
    private fun nothingSent() = assertEquals(emptyList<SentText>(), sent())

    private fun waitingOnB(sinceMs: Long) = rig.voicemail.store.update {
        it.copy(subscriptionId = 72, phase = VoicemailPhase.WAITING_FOR_CARRIER, requestedAtMs = System.currentTimeMillis() - sinceMs)
    }

    @Test
    fun help_checkAgain_andBothWaysBack_sendNothing_andKeepTheChosenSim() {
        open()
        tap("vvm_sim_1")
        openHelp()
        nothingSent()
        node("vvm_guide_check").performScrollTo()
        tap("vvm_guide_check")
        nothingSent()
        node("vvm_guide_close").performScrollTo()
        tap("vvm_guide_close")
        node("vvm_sim_1").assertIsSelected()
        openHelp()
        systemBack()
        node("vvm_sim_1").assertIsSelected()
        nothingSent()
        assertEquals(VoicemailPhase.OFF, rig.state.phase)
        assertEquals(emptyList<Int>(), rig.line.filters.toList())
    }

    @Test
    fun confirmingAfterHelp_sendsExactlyOne_onTheChosenSim() {
        open()
        tap("vvm_sim_1")
        openHelp()
        tap("vvm_guide_close")
        tap("vvm_turn_on")
        assertEquals(listOf(activationOnB), sent())
        assertEquals(72, rig.state.subscriptionId)
        assertEquals(listOf(72), rig.line.filters.toList())
        // The second tap of a double tap arrives when the phase has changed.
        rig.voicemail.turnOn(72)
        rig.drain()
        assertEquals(listOf(activationOnB), sent())
        // Help while waiting sends nothing either.
        openHelp()
        node("vvm_guide_check").performScrollTo()
        tap("vvm_guide_check")
        systemBack()
        assertEquals(listOf(activationOnB), sent())
    }

    @Test
    fun noAnswer_sendsNothingByItself_cancelSendsNothing_sendAgainSendsOneOnTheSameSim() {
        rig.line.simList = listOf(b)
        waitingOnB(sinceMs = 61_000)
        open()
        compose.onNodeWithText(rig.context.getString(R.string.vvm_no_reply_samsung)).assertIsDisplayed()
        openHelp()
        tap("vvm_guide_close")
        nothingSent()
        tap("vvm_send_again")
        node("vvm_retry_notice").assertIsDisplayed()
        tap("vvm_retry_cancel")
        nothingSent()
        tap("vvm_send_again")
        tap("vvm_retry_confirm")
        assertEquals(listOf(activationOnB), sent())
    }

    /** Two supported SIMs: a second setup text is refused, because the reply does not say which line it is for. */
    @Test
    fun noAnswer_withTwoSims_sendAgainSendsNothingAndSaysSo() {
        waitingOnB(sinceMs = 61_000)
        open()
        tap("vvm_send_again")
        tap("vvm_retry_confirm")
        node("vvm_retry_issue").assertIsDisplayed()
        nothingSent()
    }

    @Test
    fun cancelledTurnOff_sendsNothing_andTurnOffBeforeAnyAnswerSendsNoStopText() {
        waitingOnB(sinceMs = 61_000)
        open()
        tap("vvm_cancel_setup")
        tap("vvm_cancel")
        assertEquals(VoicemailPhase.WAITING_FOR_CARRIER, rig.state.phase)
        tap("vvm_cancel_setup")
        tap("vvm_confirm")
        rig.drain()
        assertEquals(VoicemailPhase.OFF, rig.state.phase)
        nothingSent()
    }

    @Test
    fun lateReply_timeoutConfirmationCannotTurnOffTheNewMailbox() {
        waitingOnB(sinceMs = 61_000)
        open()
        tap("vvm_cancel_setup")
        node("vvm_confirm").assertIsDisplayed()
        nothingSent()

        val incoming = message()
        assertTrue(rig.voicemail.store.saveLogin(rig.login()))
        rig.voicemail.store.update {
            it.copy(phase = VoicemailPhase.READY, unencryptedAccepted = true,
                messages = listOf(incoming), lastSyncAtMs = 1)
        }
        compose.waitUntil(10_000) { count("vvm_message") == 1 }
        // A dismissed prompt is safe. If still visible, its old action must be harmless.
        compose.waitForIdle()
        if (count("vvm_confirm") != 0) tap("vvm_confirm")
        rig.drain()
        nothingSent()
        assertEquals(VoicemailPhase.READY, rig.state.phase)
        assertEquals(listOf(incoming), rig.state.messages)
        assertNotNull(rig.voicemail.store.readLogin())
        assertEquals(0, count("vvm_confirm"))

        tap("vvm_turn_off")
        tap("vvm_confirm")
        rig.drain()
        assertEquals(VoicemailPhase.OFF, rig.state.phase)
        assertEquals(listOf(SentText(72, "5550102", "Deactivate:5550102")), sent())
    }

    @Test
    fun replyWhileHelpIsOpen_showsTheMailbox_andTurningOffDoesNotReopenHelp() {
        waitingOnB(sinceMs = 1_000)
        open()
        openHelp()
        assertTrue(rig.voicemail.store.saveLogin(rig.login()))
        rig.voicemail.store.update { it.copy(phase = VoicemailPhase.READY, unencryptedAccepted = true, messages = listOf(message()), lastSyncAtMs = 1) }
        compose.waitUntil(10_000) { count("vvm_guide_state") == 0 }
        node("vvm_message").assertIsDisplayed()
        assertNotNull(rig.voicemail.store.readLogin())
        assertEquals(1, rig.state.messages.size)
        nothingSent()

        tap("vvm_turn_off")
        tap("vvm_confirm")
        rig.drain()
        compose.waitForIdle()
        assertEquals(0, count("vvm_guide_state"))
        node("vvm_turn_on").assertIsDisplayed()
        // Only the stop text, once, on the same SIM.
        assertEquals(listOf(SentText(72, "5550102", "Deactivate:5550102")), sent())
    }

    @Test
    fun aReadyMailboxOffersNoHelpAndSendsNothing() {
        rig.ready()
        rig.voicemail.store.update { it.copy(subscriptionId = 72, messages = listOf(message()), lastSyncAtMs = 1) }
        val before = rig.state
        open()
        node("vvm_message").assertIsDisplayed()
        assertEquals(0, count("vvm_setup_guide"))
        assertEquals(before, rig.state)
        nothingSent()
    }

    /** An app that is there but disabled answers INSTALLED, see VoicemailStatusTest. */
    @Test
    fun samsungInstalledOrDisabled() = samsung(SamsungVoicemailState.INSTALLED, R.string.vvm_guide_samsung_present)

    @Test
    fun samsungUnknown() = samsung(SamsungVoicemailState.UNKNOWN, R.string.vvm_guide_samsung_unknown)

    private fun samsung(state: SamsungVoicemailState, text: Int) {
        rig.line.samsung = state
        open()
        openHelp()
        compose.onNodeWithText(rig.context.getString(text)).assertIsDisplayed()
        nothingSent()
        // Removed meanwhile: "Check setup again" sees it, and still only reads.
        rig.line.samsung = SamsungVoicemailState.ABSENT
        node("vvm_guide_check").performScrollTo()
        tap("vvm_guide_check")
        node("vvm_guide_state").performScrollTo()
        compose.onNodeWithText(rig.context.getString(R.string.vvm_guide_samsung_absent)).assertIsDisplayed()
        nothingSent()
    }

    @Test
    fun samsungAbsent_noHelpLink() {
        rig.line.samsung = SamsungVoicemailState.ABSENT
        open()
        node("vvm_turn_on").assertIsDisplayed()
        assertEquals(0, count("vvm_setup_guide"))
        nothingSent()
    }

    private fun message() = SavedVoicemail(1, "5555550123", System.currentTimeMillis(), 65, false, false, null)
}
