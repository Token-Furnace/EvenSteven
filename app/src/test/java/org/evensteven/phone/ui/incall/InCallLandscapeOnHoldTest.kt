package org.evensteven.phone.ui.incall

import java.io.File
import org.evensteven.phone.model.CallPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #714 landscape on-hold: a held call keeps the full control deck composed
 * (hold suppresses auto-hide) and restores the avatar/video-off block (remote
 * video is inactive while held), so a short landscape window overflowed the
 * root content column and squeezed the deck - its last child - to zero height.
 * Resume/End/Mute were then absent from the accessibility dump even though the
 * reveal state was "visible". The fix reuses the #678 scroll fallback for the
 * held landscape content column.
 *
 * Two pin layers, honestly labeled (same split as InCallLandscapeIncomingTest):
 *  - pure-logic pins on [heldLandscapeScroll], the only layer this module can
 *    execute host-side (no Robolectric/Compose UI test infra);
 *  - source-presence pins on InCallScreen.kt proving the scroll is gated and
 *    attached to the root content column, that no vertical weight spacer is
 *    left inside the scrollable column, that the reveal tap scrolls the deck
 *    into view, that the auto-hide timing/suppression is untouched, and that
 *    the deck stays inside the scrolled column (composition, not visibility).
 *    These pin wiring, not layout execution - the visual landscape on-hold
 *    proof stays owed to the emulator lane (S2 rerun per the issue).
 */
class InCallLandscapeOnHoldTest {

    private val screen: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt")
    ).first { it.exists() }.readText()

    private val logic: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallLogic.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallLogic.kt")
    ).first { it.exists() }.readText()

    private val activity: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt")
    ).first { it.exists() }.readText()

    private val coordinator: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private val cellularManager: String = listOf(
        File("src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt"),
        File("app/src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt")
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
    fun portraitNeverScrollsWhateverTheHoldState() {
        for (phase in CallPhase.entries) {
            for (onHold in listOf(false, true)) {
                assertFalse(
                    "portrait phase=$phase onHold=$onHold must keep the old layout",
                    InCallLogic.heldLandscapeScroll(landscape = false, phase = phase, onHold = onHold)
                )
            }
        }
    }

    @Test
    fun landscapeHeldCallScrolls() {
        assertTrue(InCallLogic.heldLandscapeScroll(true, CallPhase.ON_HOLD, false))
        assertTrue(InCallLogic.heldLandscapeScroll(true, CallPhase.ON_HOLD, true))
        // Remote hold can be reported while the phase is still ACTIVE; the deck
        // is forced composed and the avatar block is restored in that state too.
        assertTrue(InCallLogic.heldLandscapeScroll(true, CallPhase.ACTIVE, true))
    }

    @Test
    fun landscapeNonHeldCallKeepsOldLayout() {
        for (phase in CallPhase.entries) {
            if (phase == CallPhase.ON_HOLD) continue
            assertFalse(
                "landscape phase=$phase without hold must keep the old layout",
                InCallLogic.heldLandscapeScroll(true, phase, false)
            )
        }
        // The pre-hold landscape state from the issue evidence (ACTIVE, not held).
        assertFalse(InCallLogic.heldLandscapeScroll(true, CallPhase.ACTIVE, false))
    }

    @Test
    fun incomingPhaseNeverArmsTheOuterScrollEvenWhenRemoteHeld() {
        // #714 nested-scroll (pr719 review defect 1): remote hold can be
        // reported while the phase is still INCOMING (SipCallTransitions keeps
        // early remote hold until connected()), and isOnHold folds remoteHold
        // in at any phase - so onHold=true alone must not arm the outer scroll
        // for an incoming call or it nests with the #678 inner scroll.
        for (onHold in listOf(false, true)) {
            assertFalse(
                "landscape INCOMING onHold=$onHold must keep the #678 incoming presentation",
                InCallLogic.heldLandscapeScroll(true, CallPhase.INCOMING, onHold)
            )
        }
        // portrait never scrolls, INCOMING held included.
        assertFalse(InCallLogic.heldLandscapeScroll(false, CallPhase.INCOMING, true))
        // The held deck scroll itself is preserved for every other phase.
        assertTrue(InCallLogic.heldLandscapeScroll(true, CallPhase.ON_HOLD, false))
        assertTrue(InCallLogic.heldLandscapeScroll(true, CallPhase.ON_HOLD, true))
        assertTrue(InCallLogic.heldLandscapeScroll(true, CallPhase.ACTIVE, true))
        // Early remote hold on the other pre-connection phases keeps the outer
        // scroll: none of them composes the #678 inner scroll (incoming branch
        // is phase INCOMING only), so no same-axis nesting is possible.
        for (phase in listOf(CallPhase.DIALING, CallPhase.RINGING, CallPhase.CONNECTING)) {
            assertTrue(
                "landscape $phase early remote hold keeps the held deck scroll",
                InCallLogic.heldLandscapeScroll(true, phase, true)
            )
        }
        // Full partition lock: onHold=true arms every phase except INCOMING.
        for (phase in CallPhase.entries) {
            val expected = phase != CallPhase.INCOMING
            assertEquals(
                "landscape phase=$phase onHold=true partition",
                expected,
                InCallLogic.heldLandscapeScroll(true, phase, true)
            )
        }
    }

    @Test
    fun facadeDelegatesToTheSamePredicate() {
        for (phase in CallPhase.entries) {
            for (onHold in listOf(false, true)) {
                assertEquals(
                    heldLandscapeScroll(landscape = true, phase = phase, onHold = onHold),
                    InCallLogic.heldLandscapeScroll(landscape = true, phase = phase, onHold = onHold)
                )
            }
        }
    }

    // --------------------------------------------------- source-presence pins

    @Test
    fun scrollIsGatedOnThePredicateAtTheRootContentColumn() {
        assertTrue(
            "held-landscape predicate call missing",
            screen.contains("val heldLandscape = InCallLogic.heldLandscapeScroll(")
        )
        assertTrue(
            "root content column must scroll only in held landscape",
            screen.contains("if (heldLandscape) Modifier.verticalScroll(contentScroll) else Modifier")
        )
        assertBefore(
            screen,
            "val heldLandscape = InCallLogic.heldLandscapeScroll(",
            "Modifier.verticalScroll(contentScroll)",
            "predicate must be resolved before the column modifier uses it"
        )
    }

    @Test
    fun everyVerticalWeightSpacerInTheHeaderIsGatedOutOfTheScroll() {
        // A weighted child under an unbounded scroll height is undefined; all
        // vertical weight spacers of the header/keypad area must be gated.
        val header = screen.substringBefore("// ================= BOTTOM CONTROLS")
        val all = Regex("""Spacer\(Modifier\.weight\(1f\)\)""").findAll(header).count()
        val gated = Regex("""if \(!heldLandscape\) Spacer\(Modifier\.weight\(1f\)\)""").findAll(header).count()
        assertTrue("expected vertical weight spacers in the header area", all > 0)
        assertEquals("every header weight spacer must be gated by !heldLandscape", all, gated)
        // The horizontal weight spacer inside the deck's video Row must stay
        // ungated: a blanket replaceAll would break that row.
        assertTrue(
            "deck video-row horizontal spacer must remain",
            screen.substringAfter("// ================= BOTTOM CONTROLS")
                .contains("Spacer(Modifier.weight(1f))")
        )
    }

    @Test
    fun outerAndInnerScrollConditionsCanNeverBothBeTrue() {
        // #714 nested-scroll mutual exclusion, pinned at the composed site in
        // InCallScreen.kt (not just the predicate): the outer scroll condition
        // and the inner scroll condition share no phase.
        val outer = "if (heldLandscape) Modifier.verticalScroll(contentScroll) else Modifier"
        val inner = "if (compactIncoming) Modifier.verticalScroll(rememberScrollState()) else Modifier"
        assertTrue("outer scroll condition missing", screen.contains(outer))
        assertTrue("inner scroll condition missing", screen.contains(inner))
        // Outer gate is the heldLandscape predicate ...
        assertBefore(
            screen,
            "val heldLandscape = InCallLogic.heldLandscapeScroll(",
            outer,
            "outer scroll must be gated by the resolved predicate"
        )
        // ... which excludes INCOMING, so outer-true implies phase != INCOMING.
        assertTrue(
            "heldLandscapeScroll body must exclude the incoming phase",
            logic.contains(
                "landscape && phase != CallPhase.INCOMING && (onHold || phase == CallPhase.ON_HOLD)"
            )
        )
        // Inner gate compactIncoming is phase INCOMING first ...
        assertBefore(
            screen,
            "call.phase == CallPhase.INCOMING &&",
            "compactIncomingPresentation(",
            "inner gate must require the incoming phase before the predicate call"
        )
        assertBefore(
            screen,
            "if (call.phase == CallPhase.INCOMING) {",
            inner,
            "inner scroll must sit inside the incoming branch"
        )
        // Partition: outer-true needs phase != INCOMING, inner-true needs
        // phase == INCOMING (and landscape for both) - never both true.
        assertTrue(
            "inner gate text must carry the phase conjunction",
            screen.contains("val compactIncoming = call.phase == CallPhase.INCOMING &&")
        )
    }

    @Test
    fun dtmfBufferAppendsOnlyAfterAcceptedSend() {
        // #749: a refused/failed digit must never appear entered. The buffer
        // append is inside the accepted-send branch, after the coordinator
        // call whose Boolean is the transmission gate.
        assertBefore(
            activity,
            "if (app.callCoordinator.sendDtmf(ch)) {",
            "DtmfBuffer(current.callId, dtmfText).append(ch)",
            "DTMF buffer append must follow the accepted-send gate"
        )
        assertTrue(
            "coordinator sendDtmf must return the SIP send result / cellular gate acceptance",
            coordinator.contains("fun sendDtmf(digit: Char): Boolean")
        )
        assertTrue(
            "SIP branch must propagate the engine send result",
            coordinator.contains("CallTransportType.SIP -> sendSipDtmf(primary.callId, digit)")
        )
        // Checker DISAGREE follow-up: the cellular branch must propagate the
        // manager result, never an unconditional true (the manager refuses
        // on no-primary/callId-mismatch/non-ACTIVE and the tone player can
        // reject the press — all must surface as false).
        assertTrue(
            "CELLULAR branch must propagate the manager send result",
            coordinator.contains("CallTransportType.CELLULAR -> cellularCallManager.sendDtmf(primary.callId, digit)")
        )
        assertFalse(
            "CELLULAR branch must not discard the manager result for an unconditional true",
            coordinator.contains("cellularCallManager.sendDtmf(primary.callId, digit)\n                true")
        )
        assertTrue(
            "CellularCallManager.sendDtmf must report every refusal as false",
            cellularManager.contains("fun sendDtmf(callId: String, digit: Char): Boolean") &&
                cellularManager.contains("return dtmf.send(target, digit)")
        )
    }

    @Test
    fun deckStaysInsideTheScrolledColumn() {
        // Composition, not visibility: the scroll wraps the whole column, so
        // the deck (including the Resume tile) is composed at full height.
        assertBefore(
            screen,
            "Modifier.verticalScroll(contentScroll)",
            "// ================= BOTTOM CONTROLS (PIXEL MATERIAL YOU)",
            "scroll must be on the column that also contains the deck"
        )
        assertBefore(
            screen,
            "// ================= BOTTOM CONTROLS (PIXEL MATERIAL YOU)",
            "testTag = \"incall_hold\"",
            "hold/resume tile must sit inside the bottom controls"
        )
        assertTrue(screen.contains("testTag = \"incall_mute\""))
    }

    @Test
    fun revealTapScrollsTheDeckIntoView() {
        assertTrue(
            "reveal must react to the stage-tap interaction counter",
            screen.contains("LaunchedEffect(heldLandscape, controlsInteraction, contentScroll.maxValue)")
        )
        assertTrue(
            "reveal must scroll to the bottom (deck) when held in landscape",
            screen.contains("if (heldLandscape) contentScroll.animateScrollTo(contentScroll.maxValue)")
        )
    }

    @Test
    fun autoHideTimingAndSuppressionUnchanged() {
        assertTrue(logic.contains("const val CONTROLS_AUTO_HIDE_MS: Long = 4_000L"))
        assertTrue(screen.contains("delay(CONTROLS_AUTO_HIDE_MS)"))
        assertTrue(screen.contains("InCallLogic.autoHideSuppressedByMode(keypadVisible, call.isOnHold)"))
    }
}
