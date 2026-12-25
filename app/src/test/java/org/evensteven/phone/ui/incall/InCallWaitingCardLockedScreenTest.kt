package org.evensteven.phone.ui.incall

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #827 GAP 2 - target file: app/src/test/java/org/evensteven/phone/ui/incall/
 * InCallWaitingCardLockedScreenTest.kt (new; beside InCallRegressionTest.kt).
 *
 * The acceptance audit gap: no integration test that the call-waiting card
 * appears on a LOCKED screen during a live SIP call. InCallLogic.showsSimCallWaitingCard
 * is pinned in isolation (app/src/test/java/org/evensteven/phone/ui/incall/
 * InCallRegressionTest.kt showsSimCallWaitingCard_onlyForRingingSimBesideActiveSip) and the
 * FSI predicates in app/src/test/java/org/evensteven/phone/service/FullScreenIntentCompatTest.kt;
 * configureLockScreenFlags itself has no test at all (grep: only production hits).
 *
 * JVM source/manifest pin (precedent: InCallRecentsExclusionTest.kt - "the runtime
 * behaviour is verified on an emulator"): the locked-screen chain is manifest flags +
 * onCreate wiring + card branch + card action wiring, all in InCallActivity /
 * InCallScreen / AndroidManifest.xml. Behavioural Compose test infra does not exist
 * in this repo (no Robolectric; ui-test-junit4 is androidTest-only).
 */
class InCallWaitingCardLockedScreenTest {

    private val manifest: String = listOf(
        File("src/main/AndroidManifest.xml"),
        File("app/src/main/AndroidManifest.xml")
    ).first { it.exists() }.readText()

    private val activity: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt")
    ).first { it.exists() }.readText()

    private val screen: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt")
    ).first { it.exists() }.readText()

    private val activityBlock: String =
        manifest.substringAfter("android:name=\".ui.incall.InCallActivity\"")
            .substringBefore("<!-- Default Phone App InCallService")

    // -- the activity itself shows over the lock screen ----------------------

    @Test
    fun incallActivityIsShowWhenLockedInTheManifestAndAtRuntime() {
        assertTrue("manifest showOnLockScreen", activityBlock.contains("android:showOnLockScreen=\"true\""))
        assertTrue("manifest showWhenLocked", activityBlock.contains("android:showWhenLocked=\"true\""))
        assertTrue("manifest turnScreenOn", activityBlock.contains("android:turnScreenOn=\"true\""))
        // Runtime backstop for < O_MR1 and the keep-screen-on flag.
        val onCreate = activity.substringAfter("override fun onCreate(savedInstanceState: Bundle?) {")
            .substringBefore("setContent {")
        assertTrue("configureLockScreenFlags must run in onCreate before the UI is built", onCreate.contains("configureLockScreenFlags()"))
        val flags = activity.substringAfter("private fun configureLockScreenFlags() {").substringBefore("\n    }")
        assertTrue("O_MR1+ runtime show-when-locked", flags.contains("setShowWhenLocked(true)"))
        assertTrue("O_MR1+ turn screen on", flags.contains("setTurnScreenOn(true)"))
        assertTrue("pre-O_MR1 window flags", flags.contains("FLAG_SHOW_WHEN_LOCKED or"))
        assertTrue("pre-O_MR1 turn screen on flag", flags.contains("FLAG_TURN_SCREEN_ON"))
        assertTrue("screen stays on in both branches", flags.contains("FLAG_KEEP_SCREEN_ON"))
        assertFalse("the locked-screen visibility must never be cleared", activity.contains("setShowWhenLocked(false)"))
    }

    // -- the card renders inside that same activity ---------------------------

    @Test
    fun theWaitingCardBranchGatesOnTheFacadePredicateAndNeverTheGenericBanner() {
        val card = screen.substringAfter("val secondaryCall = secondary")
            .substringBefore("// Secondary / Held Call Banner (Swap / Merge)")
        assertTrue(
            "card branch must ask the facade predicate",
            card.contains("InCallLogic.showsSimCallWaitingCard(call.transportType, call.phase, secondaryCall)")
        )
        assertTrue("card surface tag", card.contains(".testTag(\"incall_call_waiting_card\")"))
        assertTrue("decline button tag", card.contains("Modifier.testTag(InCallTags.CALL_WAITING_DECLINE)"))
        assertTrue("answer button tag", card.contains("Modifier.testTag(InCallTags.CALL_WAITING_ANSWER)"))
        assertTrue("decline press then action", card.contains("eventsSink.press(InCallTags.CALL_WAITING_DECLINE)"))
        assertTrue("answer press then action", card.contains("eventsSink.press(InCallTags.CALL_WAITING_ANSWER)"))
        assertTrue("decline dispatches onDeclineWaiting()", card.contains("onDeclineWaiting()"))
        assertTrue("answer dispatches onAnswerWaiting()", card.contains("onAnswerWaiting()"))
        // The waiting card replaces the generic Swap banner for the same state.
        val banner = screen.substringAfter("// Secondary / Held Call Banner (Swap / Merge)")
            .substringBefore("val secondaryInfo = secondaryCall!!")
        assertTrue(
            "generic banner must yield to the waiting card",
            banner.contains("!InCallLogic.showsSimCallWaitingCard(")
        )
        assertTrue(banner.contains("InCallLogic.showsSecondaryBanner(secondaryCall)"))
    }

    // -- the card actions target the waiting SIM call by id+transport ---------

    @Test
    fun theCardActionsActOnTheLiveSecondaryCellularCall() {
        val answer = activity.substringAfter("onAnswerWaiting = {").substringBefore("onDeclineWaiting = {")
        assertTrue("answer reads the remembered secondary at tap time", answer.contains("val waiting = currentSecondary"))
        assertTrue("answer is cellular-only", answer.contains("waiting.transportType == CallTransportType.CELLULAR"))
        assertTrue("answer dispatches by id+transport", answer.contains("answerCurrentOrById("))
        assertTrue(answer.contains("waiting.callId"))
        assertTrue(answer.contains("waiting.transportType"))
        val decline = activity.substringAfter("onDeclineWaiting = {").substringBefore("onSwap = {")
        assertTrue("decline reads the remembered secondary", decline.contains("val waiting = currentSecondary"))
        assertTrue("decline is cellular-only", decline.contains("waiting.transportType == CallTransportType.CELLULAR"))
        assertTrue("decline dispatches by id+transport", decline.contains("declineCurrentOrById("))
        assertTrue(decline.contains("waiting.callId"))
        // #827: decline leaves the SIP call untouched - no park on this path.
        assertFalse("decline must not park SIP", decline.contains("pauseActiveSipCallIfAny"))
        assertFalse("decline must not hold SIP", decline.contains("setSipHold"))
    }

    @Test
    fun theRememberedSecondaryIsReReadAtTapTimeNotCapturedOnce() {
        val declaration = activity.substringAfter("val currentSecondary by rememberUpdatedState(")
            .substringBefore("\n")
        assertTrue("secondary must be remembered updated so taps see the live call", declaration.contains("callState.secondaryCall"))
    }
}
