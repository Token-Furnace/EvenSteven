package org.evensteven.phone.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #750 RECENTS call-back rule guard.
 *
 * Rule under test: a line that cannot place a call gets a GREY action button with a
 * short reason; tapping it starts no call and opens no dialog. The RECENTS call-back
 * surface must use the dialpad's own availability/reason rule
 * (sipLineAvailability / simLineAvailability / dialpadReasonFor, DialpadDecision.kt)
 * instead of being unconditionally clickable.
 *
 * The two wiring tests fail on the pre-fix tree (the card has no line snapshot and
 * the circle has no enabled gate) and pass with the fix. The other five are
 * invariants that hold before and after: the dialpad rule itself stays the single
 * rule, the callback still routes through the coordinator, and the contacts card,
 * the dialpad video gating and PR#1132 video surfaces are not touched.
 */
class RecentsCallCardRuleGuardTest {

    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.firstOrNull { it.exists() }?.readText()
            ?: error("missing source: $path")
    }

    private val cardSource = source("src/main/java/org/evensteven/phone/ui/RecentsCallCardSheet.kt")
    private val hostSource = source("src/main/java/org/evensteven/phone/ui/MainActivity.kt")
    private val decisionSource = source("src/main/java/org/evensteven/phone/ui/dialpad/DialpadDecision.kt")
    private val dialpadSheetSource = source("src/main/java/org/evensteven/phone/ui/dialpad/DialpadSheet.kt")
    private val callButtonsSource = source("src/main/java/org/evensteven/phone/ui/dialpad/DialpadCallButtons.kt")
    private val contactSheetSource = source("src/main/java/org/evensteven/phone/ui/contacts/ContactCardSheet.kt")

    /** The CardActionCircle block that renders [labelResource], from its call to its test tag. */
    private fun circleBlock(labelResource: String, tag: String): String {
        val labelAt = cardSource.indexOf(labelResource)
        assertTrue("missing $labelResource in the card", labelAt >= 0)
        val start = cardSource.lastIndexOf("CardActionCircle(", labelAt)
        assertTrue("missing CardActionCircle before $labelResource", start >= 0)
        val endAt = cardSource.indexOf(tag, labelAt)
        assertTrue("missing test tag $tag", endAt > labelAt)
        return cardSource.substring(start, endAt + tag.length)
    }

    // ---------------------------------------------------------------- wiring (fail now)

    @Test
    fun cardReceivesAvailableLinesSnapshotAndHostFeedsIt() {
        assertTrue(
            "RecentsCallCardSheet must take an AvailableLinesSnapshot",
            cardSource.contains("availableLines: AvailableLinesSnapshot")
        )
        assertTrue(
            "card must import AvailableLinesSnapshot from the model",
            cardSource.contains("import org.evensteven.phone.model.AvailableLinesSnapshot")
        )
        assertTrue(
            "host must pass the live snapshot into the card",
            hostSource.contains("availableLines = availableLines")
        )
        val callAt = hostSource.indexOf("RecentsCallCardSheet(")
        assertTrue("host must construct the card", callAt >= 0)
        val callEnd = hostSource.indexOf("\n        )", callAt)
        assertTrue("card call block must be found", callEnd > callAt)
        assertTrue(
            "the snapshot argument must be inside the card call",
            hostSource.substring(callAt, callEnd).contains("availableLines = availableLines")
        )
    }

    @Test
    fun callBackIsGatedByDialpadRuleAndCircleHonoursEnabled() {
        assertTrue(
            "call-back enablement must come from the dialpad dual-button rule",
            cardSource.contains("dialpadDualCallButtonState(")
        )
        assertTrue(
            "call-back reason must come from the dialpad reason rule",
            cardSource.contains("dialpadReasonFor(")
        )
        assertTrue(
            "card must use the SIP availability rule",
            cardSource.contains("sipLineAvailability")
        )
        assertTrue(
            "card must use the SIM availability rule",
            cardSource.contains("simLineAvailability")
        )
        assertTrue(
            "CardActionCircle must gain an enabled parameter",
            cardSource.contains("enabled: Boolean")
        )
        assertTrue(
            "CardActionCircle must honour enabled in its clickable modifier",
            cardSource.contains("clickable(enabled = enabled")
        )
        val callBack = circleBlock(
            "label = stringResource(R.string.call_back)",
            "testTag = \"recents_call_card_call_back\""
        )
        assertTrue(
            "call-back must pass the computed enabled flag",
            callBack.contains("enabled = ")
        )
        assertTrue(
            "call-back must pass a short reason for the greyed state",
            callBack.contains("reason = ")
        )
    }

    // ------------------------------------------------------------- invariants (pass now/after)

    @Test
    fun dialpadRuleFunctionsRemainTheSingleRule() {
        assertTrue(
            "sipLineAvailability must remain the pure SIP availability rule",
            decisionSource.contains("fun sipLineAvailability(")
        )
        assertTrue(
            "simLineAvailability must remain the pure SIM availability rule",
            decisionSource.contains("fun simLineAvailability(")
        )
        assertTrue(
            "dialpadReasonFor must remain the reason selector",
            decisionSource.contains("fun dialpadReasonFor(")
        )
        assertTrue(
            "DialpadSheet must still derive its state from the same rule",
            dialpadSheetSource.contains("selectedLineAvailability(") &&
                dialpadSheetSource.contains("dialpadReasonFor(") &&
                dialpadSheetSource.contains("dialpadDualCallButtonState(")
        )
    }

    @Test
    fun callBackStillRoutesThroughCoordinatorLineChoice() {
        val hostCallbackAt = hostSource.indexOf("onCallBack = {")
        assertTrue("host must still wire the card callback", hostCallbackAt >= 0)
        val hostCallback = hostSource.substring(
            hostCallbackAt,
            hostSource.indexOf("\n            },", hostCallbackAt)
        )
        assertTrue(
            "callback must still ask the coordinator to resolve the line",
            hostCallback.contains("handleListTap(") && hostCallback.contains("TapSource.Recent(")
        )
        val callBack = circleBlock(
            "label = stringResource(R.string.call_back)",
            "testTag = \"recents_call_card_call_back\""
        )
        assertTrue(
            "enabled call-back must still dismiss and invoke onCallBack",
            callBack.contains("onDismiss()") && callBack.contains("onCallBack()")
        )
        assertTrue(
            "call-back tag must stay",
            cardSource.contains("testTag = \"recents_call_card_call_back\"")
        )
    }

    @Test
    fun contactsCardCallSurfaceUntouched() {
        assertTrue(
            "contacts card keeps its own quick call action",
            contactSheetSource.contains("onCallDefault")
        )
        assertTrue(
            "contacts card keeps its ContactActionCircle",
            contactSheetSource.contains("ContactActionCircle(")
        )
        assertFalse(
            "contacts card must not gain the recents line snapshot gate",
            contactSheetSource.contains("availableLines")
        )
        assertFalse(
            "contacts card must not use the dialpad dual-button rule",
            contactSheetSource.contains("dialpadDualCallButtonState(")
        )
    }

    @Test
    fun dialpadVideoGatingUntouched() {
        assertTrue(
            "dialpad SIP video button stays gated by the same SIP rule as audio",
            callButtonsSource.contains("enabled = state.canCallSip") &&
                callButtonsSource.contains("onSipVideoClick")
        )
        assertTrue(
            "audio and video share the same canCallSip gate (two button constructions)",
            callButtonsSource.split("enabled = state.canCallSip").size == 3
        )
        assertTrue(
            "dialpad sheet still routes video through withVideo = true",
            dialpadSheetSource.contains("withVideo = true")
        )
    }

    @Test
    fun recentsCardAddsNoUngatedVideoSurface() {
        assertFalse(
            "the RECENTS card must not add a video button (out of scope, PR#1132 untouched)",
            cardSource.contains("withVideo") || cardSource.contains("Videocam")
        )
        val callIconAt = cardSource.indexOf("Icons.Rounded.Call")
        assertTrue("card must keep its call-back icon", callIconAt >= 0)
        assertEquals(
            "the card must have exactly one Call action (the call-back)",
            callIconAt,
            cardSource.lastIndexOf("Icons.Rounded.Call")
        )
    }
}