package org.evensteven.phone.telecom

import android.telecom.Call
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #895 wiring pin: when Telecom places a call in STATE_SELECT_PHONE_ACCOUNT
 * (two SIMs, no default), EvenSteven must answer the selection instead of
 * sitting on CONNECTING forever. Source-inspection (CellularCallManager needs
 * an Android runtime); mirrors CellularCallCaptureAfterDisconnectTransitionTest.
 */
class CellularSelectPhoneAccountWiringTest {
    private val source: String = listOf(
        File("app/src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt"),
        File("src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt")
    ).first { it.exists() }.readText()

    private fun section(start: String, end: String): String =
        runCatching { source.substringAfter(start).substringBefore(end) }.getOrDefault("")

    private val onCallAddedBody: String
        get() = section("fun onCallAdded(service: InCallService, call: Call) {", "\n    fun onCallRemoved(service")

    private val onStateChangedBody: String
        get() = section("override fun onStateChanged(c: Call, state: Int) {", "override fun onDetailsChanged")

    @Test
    fun onCallAdded_routesSelectPhoneAccountToChooser() {
        assertTrue("onCallAdded must detect STATE_SELECT_PHONE_ACCOUNT",
            onCallAddedBody.contains("STATE_SELECT_PHONE_ACCOUNT") ||
                onCallAddedBody.contains("handleSelectPhoneAccount"))
        assertTrue("onCallAdded must route to chooser/handler",
            onCallAddedBody.contains("handleSelectPhoneAccount"))
    }

    @Test
    fun onStateChanged_routesSelectPhoneAccountToChooser() {
        assertTrue("onStateChanged must detect STATE_SELECT_PHONE_ACCOUNT",
            onStateChangedBody.contains("STATE_SELECT_PHONE_ACCOUNT") ||
                onStateChangedBody.contains("handleSelectPhoneAccount"))
        assertTrue("onStateChanged must route to chooser/handler",
            onStateChangedBody.contains("handleSelectPhoneAccount"))
    }

    @Test
    fun handler_usesChooserAndAnswersSelection() {
        assertTrue("manager must call the pure chooser",
            source.contains("choosePhoneAccount"))
        assertTrue("manager must answer selection on the call",
            source.contains("phoneAccountSelected"))
        assertTrue("manager must consider call-capable phone accounts",
            source.contains("getCallCapablePhoneAccounts"))
        assertTrue("manager must filter to SIM/cellular (exclude SIP/self-managed)",
            source.contains("SipTelecomHelper.ACCOUNT_ID") && source.contains("handleSelectPhoneAccount"))
    }

    @Test
    fun promptShowsPickerBeforeRequestAndSkipsInCallActivity() {
        val prompt = section("SelectPhoneAccountDecision.PromptUser -> {", "SelectPhoneAccountDecision.FailCall ->")
        assertTrue("bring MainActivity forward before publishing the request",
            prompt.indexOf("context.startActivity") in 0 until prompt.indexOf("requestSelectPhoneAccount"))
        assertTrue("record this call for the later in-call handoff",
            prompt.contains("selectPhoneAccountPromptedCalls.add(call)"))
        assertFalse("do not cover the picker with InCallActivity in the prompt branch",
            prompt.contains("launchInCallScreenIfNeeded"))
        assertTrue("skip the ordinary onCallAdded launch while the prompt is shown",
            onCallAddedBody.contains("!promptingForPhoneAccount"))
    }

    @Test
    fun selectedCallHandsOffOnceAndCancelDoesNotLaunchInCallActivity() {
        assertTrue("live transitions after the selection reopen normal in-call UI",
            onStateChangedBody.contains("selectPhoneAccountPromptedCalls.remove(c)") &&
                onStateChangedBody.contains("isPhoneAccountSelectionHandoffState(state)") &&
                onStateChangedBody.contains("launchInCallScreenIfNeeded(isIncoming = false)"))
        assertTrue("dismiss still disconnects the unresolved call",
            source.contains("onDismiss = { if (call in calls) disconnectSelectAccountFailure(call) }"))
        listOf(Call.STATE_CONNECTING, Call.STATE_DIALING, Call.STATE_ACTIVE, Call.STATE_HOLDING)
            .forEach { assertTrue("state $it must hand off", isPhoneAccountSelectionHandoffState(it)) }
        listOf(Call.STATE_SELECT_PHONE_ACCOUNT, Call.STATE_DISCONNECTING, Call.STATE_DISCONNECTED)
            .forEach { assertFalse("state $it must not hand off", isPhoneAccountSelectionHandoffState(it)) }
    }

    @Test
    fun nonPromptControlKeepsImmediateInCallLaunchAndNoMainActivityLaunch() {
        val autoSelect = section("is SelectPhoneAccountDecision.AutoSelect -> {", "SelectPhoneAccountDecision.PromptUser -> {")
        assertTrue("automatic selection still answers the chosen account",
            autoSelect.contains("phoneAccountSelected"))
        assertFalse("automatic selection must not foreground MainActivity",
            autoSelect.contains("MainActivity"))
        assertTrue("ordinary/nonprompt calls keep the usual immediate in-call launch",
            onCallAddedBody.contains("!promptingForPhoneAccount) launchInCallScreenIfNeeded(isIncoming)"))
    }

    @Test
    fun lockedPhone_asksToUnlockWithoutShowingTheAppOverTheLockScreen() {
        val activity = main("ui/MainActivity.kt")
        listOf("override fun onNewIntent(", "override fun onResume(").forEach {
            assertTrue("$it must ask to unlock for a waiting SIM question",
                activity.substringAfter(it).substringBefore("\n    }").contains("lockedLinePickerUnlock.askIfNeeded()"))
        }
        (activity + main("ui/LockedLinePickerUnlock.kt")).let {
            assertTrue(it.contains("requestDismissKeyguard(activity"))
            assertFalse("history and messages must stay behind the lock screen", it.contains("setShowWhenLocked"))
        }
    }

    @Test
    fun pickerNamesTheNumberBeingCalled() {
        assertTrue(source.contains("number = extractNumber(call)"))
        val picker = main("ui/MainActivity.kt").substringAfter("selectPhoneAccountRequest?.let { req ->")
            .substringBefore("onDismiss")
        assertTrue(picker.contains("targetDisplay = req.number"))
        assertTrue("a tap next to the question must not end the call",
            picker.contains("dismissOnClickOutside = false"))
    }

    @Test
    fun callThatEndsByItselfTakesTheQuestionAway() {
        assertTrue(section("private fun releaseCall(call: Call): Boolean {", "\n    }\n")
            .contains("clearSelectPhoneAccountRequest(callKey)"))
    }

    private fun main(path: String): String = listOf("app/src", "src")
        .map { File("$it/main/java/org/evensteven/phone/$path") }.first { it.exists() }.readText()

    @Test
    fun mapPhase_handlesState11Explicitly() {
        val phaseSource = listOf(
            File("telecom-sim/src/main/kotlin/org/evensteven/phone/telecom/TelecomCallPhase.kt"),
            File("../telecom-sim/src/main/kotlin/org/evensteven/phone/telecom/TelecomCallPhase.kt")
        ).first { it.exists() }.readText()
        assertTrue("mapPhase must mention STATE_SELECT_PHONE_ACCOUNT / 11",
            phaseSource.contains("11") && phaseSource.contains("SELECT_PHONE_ACCOUNT"))
    }
}
