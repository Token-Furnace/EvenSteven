package org.evensteven.phone.ui.incall

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #678 landscape incoming: the full-screen Answer/Decline controls must stay
 * on-screen and tappable when a call arrives in landscape (short window
 * height), including small-height landscape. Portrait behavior is unchanged.
 *
 * Two pin layers, honestly labeled:
 *  - pure-logic pins on [compactIncomingPresentation] (the extracted threshold
 *    decision, the highest layer this module can execute host-side): portrait
 *    never compacts at any height or font scale; landscape compacts below the
 *    window-height threshold or at fontScale >= 1.2f; the boundary itself.
 *    These run as ordinary JUnit with no Android runtime.
 *  - source-presence pins on InCallScreen.kt: the composable cannot run
 *    host-side (no Robolectric/Compose UI infra in this module, precedent
 *    CrossTransportCoordinatorOrderingTest), so these prove the compact
 *    presentation is wired at every site the fix touches, in source. They pin
 *    wiring, not layout execution - the visual on-screen proof stays owed to
 *    the emulator lane (R3b/R3c rerun + portrait regression per the issue).
 */
class InCallLandscapeIncomingTest {

    private val screen: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt")
    ).first { it.exists() }.readText()

    private val logic: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallLogic.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallLogic.kt")
    ).first { it.exists() }.readText()

    private fun assertBefore(container: String, first: String, second: String, label: String) {
        val firstAt = container.indexOf(first)
        val secondAt = container.indexOf(second)
        assertTrue("$label: missing '$first'", firstAt >= 0)
        assertTrue("$label: missing '$second'", secondAt >= 0)
        assertTrue("$label: '$first' must precede '$second'", firstAt < secondAt)
    }

    // ---------------------------------------------------------- pure predicate

    @Test
    fun portraitNeverCompactsAtAnyHeightOrFontScale() {
        for (heightDp in listOf(100f, 411f, 520f, 914f, 1200f)) {
            for (fontScale in listOf(1f, 1.19f, 1.2f, 2f)) {
                val got = InCallLogic.compactIncomingPresentation(
                    landscape = false, windowHeightDp = heightDp, fontScale = fontScale
                )
                assertFalse("portrait height=$heightDp font=$fontScale must stay spacious", got)
            }
        }
    }

    @Test
    fun landscapeCompactsBelowThresholdAndBoundaryStaysSpacious() {
        assertTrue(InCallLogic.compactIncomingPresentation(true, 100f, 1f))
        assertTrue(InCallLogic.compactIncomingPresentation(true, 411f, 1f))
        assertTrue(InCallLogic.compactIncomingPresentation(true, 519.99f, 1f))
        assertFalse(InCallLogic.compactIncomingPresentation(true, 520f, 1f))
        assertFalse(InCallLogic.compactIncomingPresentation(true, 800f, 1f))
        assertFalse(InCallLogic.compactIncomingPresentation(true, 914f, 1f))
    }

    @Test
    fun landscapeLargeFontCompactsEvenOnTallWindows() {
        assertTrue(InCallLogic.compactIncomingPresentation(true, 800f, 1.2f))
        assertTrue(InCallLogic.compactIncomingPresentation(true, 914f, 2f))
        assertFalse(InCallLogic.compactIncomingPresentation(true, 800f, 1.19f))
        assertTrue(InCallLogic.compactIncomingPresentation(true, 411f, 0.999f))
    }

    @Test
    fun thresholdConstantIsPinnedAtFiveTwentyDp() {
        assertTrue(logic.contains("COMPACT_INCOMING_MAX_WINDOW_HEIGHT_DP = 520f"))
    }

    // --------------------------------------------------- source-presence pins

    @Test
    fun compactGateWiresOrientationPhaseAndPredicate() {
        assertTrue("incoming phase gate missing", screen.contains("call.phase == CallPhase.INCOMING &&"))
        assertTrue("orientation gate missing", screen.contains("ORIENTATION_LANDSCAPE"))
        assertTrue("predicate call missing", screen.contains("compactIncomingPresentation("))
        assertBefore(
            screen,
            "call.phase == CallPhase.INCOMING &&",
            "compactIncomingPresentation(",
            "phase gate must precede the predicate call"
        )
    }

    @Test
    fun compactSitesAreWired() {
        assertTrue(screen.contains("if (keypadVisible || compactIncoming || transcript) 8.dp else 28.dp"))
        assertTrue(screen.contains("maxLines = if (keypadVisible || compactIncoming || transcript || compactHeader) 1 else 2,"))
        // #37: only a labelled caller keeps the number line in the compact layout.
        assertTrue(screen.contains("val roomForNumber = !compactIncoming || peer.personalLabel != null"))
        assertTrue(screen.contains("roomForNumber && !transcript && savedNumber != null"))
        assertTrue(screen.contains("!compactIncoming && call.detailBadge.isNotBlank()"))
        assertTrue(screen.contains("height(if (compactIncoming) 52.dp else 64.dp)"))
        assertTrue(screen.contains("height(if (compactIncoming) 48.dp else 58.dp)"))
    }

    @Test
    fun compactAvatarDropPrecedesBottomControls() {
        assertBefore(
            screen,
            "#678 landscape incoming: drop the pulsing avatar",
            "BOTTOM CONTROLS (PIXEL MATERIAL YOU)",
            "avatar drop must precede the bottom controls"
        )
    }

    @Test
    fun compactScrollFallbackWiredInsideIncomingBranch() {
        assertBefore(
            screen,
            "if (call.phase == CallPhase.INCOMING) {",
            "compactIncoming) Modifier.verticalScroll(rememberScrollState()) else Modifier",
            "scroll fallback must sit inside the incoming branch"
        )
    }

    @Test
    fun activeCallDeckHeightsUntouchedByCompactGate() {
        // The active-call deck keeps its fixed heights: compact must not reach it.
        val deckHangup = screen.substringAfter("Iconic Pixel Red Pill Hang-Up Button (always visible)")
        assertTrue("deck hangup height must stay fixed 60dp", deckHangup.contains(".height(60.dp)"))
        assertTrue("deck hangup width must stay fixed", deckHangup.contains(".fillMaxWidth(0.56f)"))
        assertTrue(
            "deck hangup must not reference compactIncoming",
            deckHangup.indexOf("compactIncoming") == -1
        )
    }
}
