package org.evensteven.phone.ui.dialpad

import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.DeviceContact
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.LineTransportKind
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SipLineDescriptor
import org.evensteven.phone.routing.EmergencyNumberDetector
import org.evensteven.phone.routing.SipTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavioural regression tests for the pure dialpad decisions extracted from
 * `DialpadSheet` (see `DialpadDecision.kt` / `DialpadState.kt`).
 *
 * The scenarios pin the fail-closed transport strictness of the old sheet:
 * a SIM must never dial a SIP-shaped target (and vice versa), a stale or
 * disabled selection must never silently jump to another line, and the
 * documented quirks (keyboard-Go ignoring ALWAYS_ASK, the dual SIM label
 * ignoring sessionPickedLine, ...) are preserved deliberately.
 */
class DialpadDecisionRegressionTest {

    private val sim1Id = CallLineId.Sim("com.android.phone", "com.android.phone.TelephonyConnectionService", "sim_sub_1", 0)
    private val sim2Id = CallLineId.Sim("com.android.phone", "com.android.phone.TelephonyConnectionService", "sim_sub_2", 0)
    private val deletedSimId = CallLineId.Sim("com.android.phone", "com.android.phone.TelephonyConnectionService", "sim_sub_deleted", 0)
    private val sip1Id = CallLineId.Sip("sip_pbx_1")
    private val sip2Id = CallLineId.Sip("sip_zadarma_2")
    private val deletedSipId = CallLineId.Sip("deleted_sip")

    private val sim1 = SimLineDescriptor(sim1Id, 0, "Carrier A", customName = "Personal", phoneNumber = "+12025550101")
    private val sim2 = SimLineDescriptor(sim2Id, 1, "Carrier B", customName = "Work", phoneNumber = "+12025550102")

    private fun sip(accountId: String, displayName: String, username: String, domain: String) = SipLineDescriptor(
        accountId = accountId,
        displayName = displayName,
        username = username,
        domain = domain,
        enabled = true,
        registrationState = RegistrationState.REGISTERED,
        registrationDetail = "OK"
    )

    private val sip1 = sip(sip1Id.accountId, "Local PBX", "101", "pbx.local")
    private val sip2 = sip(sip2Id.accountId, "Zadarma", "202", "sip.zadarma.com")
    private val sip1Disabled = sip1.copy(enabled = false)
    private val sip2Disabled = sip2.copy(enabled = false)

    private val emergencyDetector = EmergencyNumberDetector { it in setOf("112", "911") }

    private val twoSimTwoSipLines = AvailableLinesSnapshot(sims = listOf(sim1, sim2), sips = listOf(sip1, sip2))
    private val twoSimOneSipLines = AvailableLinesSnapshot(sims = listOf(sim1, sim2), sips = listOf(sip1))
    private val oneSimTwoSipLines = AvailableLinesSnapshot(sims = listOf(sim1), sips = listOf(sip1, sip2))
    private val oneSimOneSipLines = AvailableLinesSnapshot(sims = listOf(sim1), sips = listOf(sip1))
    private val noSimOneSipLines = AvailableLinesSnapshot(sims = emptyList(), sips = listOf(sip1))
    private val noSimTwoSipLines = AvailableLinesSnapshot(sims = emptyList(), sips = listOf(sip1, sip2))

    private val bob = DeviceContact(id = "contact_bob", name = "Bob", number = "2025550101")
    private val carol = DeviceContact(id = "contact_carol", name = "Carol", number = "2025550102")
    private val dave = DeviceContact(id = "contact_dave", name = "Dave", number = "3035550103")
    private val eve = DeviceContact(id = "contact_eve", name = "Eve", number = "1209999")

    /**
     * Builds a [DialpadActionInput] wired exactly like the sheet wires it:
     * `isSipLikeInput` from `SipTarget.looksLikeSipTarget`, `isEmergencyNumber`
     * from `dialpadIsEmergency` with the test detector, and the resolved
     * selection from `resolveDialpadLines`.
     */
    private fun inputFor(
        rawNumber: String,
        lines: AvailableLinesSnapshot,
        selectedLineId: CallLineId?,
        callButtonMode: DialpadCallButtonMode = DialpadCallButtonMode.SELECTED_LINE,
        listTapBehavior: ListTapBehavior = ListTapBehavior.SMART_REMEMBER,
        sessionPickedLine: Boolean = false,
        forceEmergencyViaSim: Boolean = false,
        quickMatches: List<DeviceContact> = emptyList()
    ): DialpadActionInput = DialpadActionInput(
        rawNumber = rawNumber,
        lines = lines,
        resolved = resolveDialpadLines(lines, selectedLineId),
        callButtonMode = callButtonMode,
        isSipLikeInput = SipTarget.looksLikeSipTarget(rawNumber),
        isEmergencyNumber = dialpadIsEmergency(rawNumber, emergencyDetector),
        forceEmergencyViaSim = forceEmergencyViaSim,
        listTapBehavior = listTapBehavior,
        sessionPickedLine = sessionPickedLine,
        quickMatches = quickMatches
    )

    private fun singleStateFor(
        rawNumber: String,
        lines: AvailableLinesSnapshot,
        selectedLineId: CallLineId?,
        callButtonMode: DialpadCallButtonMode = DialpadCallButtonMode.SELECTED_LINE,
        listTapBehavior: ListTapBehavior = ListTapBehavior.SMART_REMEMBER,
        sessionPickedLine: Boolean = false,
        forceEmergencyViaSim: Boolean = false
    ): DialpadSingleButtonState = dialpadSingleButtonState(
        rawNumber = rawNumber,
        resolved = resolveDialpadLines(lines, selectedLineId),
        callButtonMode = callButtonMode,
        isSipLikeInput = SipTarget.looksLikeSipTarget(rawNumber),
        isEmergencyNumber = dialpadIsEmergency(rawNumber, emergencyDetector),
        forceEmergencyViaSim = forceEmergencyViaSim,
        listTapBehavior = listTapBehavior,
        sessionPickedLine = sessionPickedLine
    )

    // =========================================================================
    // Line resolution / selector kind
    // =========================================================================

    @Test
    fun resolveDialpadLines_validSimSelection() {
        assertEquals(
            ResolvedDialpadLines(
                selectedSim = sim1,
                selectedSip = null,
                hasValidSelectedLine = true,
                hasStaleSelection = false
            ),
            resolveDialpadLines(twoSimTwoSipLines, sim1Id)
        )
    }

    @Test
    fun resolveDialpadLines_validSipSelection() {
        assertEquals(
            ResolvedDialpadLines(
                selectedSim = null,
                selectedSip = sip1,
                hasValidSelectedLine = true,
                hasStaleSelection = false
            ),
            resolveDialpadLines(twoSimTwoSipLines, sip1Id)
        )
    }

    @Test
    fun resolveDialpadLines_nullSelectionIsNeitherValidNorStale() {
        assertEquals(
            ResolvedDialpadLines(
                selectedSim = null,
                selectedSip = null,
                hasValidSelectedLine = false,
                hasStaleSelection = false
            ),
            resolveDialpadLines(twoSimTwoSipLines, null)
        )
    }

    @Test
    fun resolveDialpadLines_disabledSipSelectionIsStaleAndUnresolved() {
        val lines = AvailableLinesSnapshot(sims = listOf(sim1), sips = listOf(sip1Disabled))
        assertEquals(
            ResolvedDialpadLines(
                selectedSim = null,
                selectedSip = null,
                hasValidSelectedLine = false,
                hasStaleSelection = true
            ),
            resolveDialpadLines(lines, sip1Id)
        )
    }

    @Test
    fun resolveDialpadLines_deletedSimSelectionIsStaleAndUnresolved() {
        assertEquals(
            ResolvedDialpadLines(
                selectedSim = null,
                selectedSip = null,
                hasValidSelectedLine = false,
                hasStaleSelection = true
            ),
            resolveDialpadLines(twoSimTwoSipLines, deletedSimId)
        )
    }

    @Test
    fun selectorKind_simSipAndNoLine() {
        assertEquals(
            DialpadSelectorKind.SIM,
            dialpadSelectorKind(resolveDialpadLines(twoSimTwoSipLines, sim2Id))
        )
        assertEquals(
            DialpadSelectorKind.SIP,
            dialpadSelectorKind(resolveDialpadLines(twoSimTwoSipLines, sip2Id))
        )
        assertEquals(
            DialpadSelectorKind.NO_VALID_LINE,
            dialpadSelectorKind(resolveDialpadLines(twoSimTwoSipLines, null))
        )
        assertEquals(
            DialpadSelectorKind.NO_VALID_LINE,
            dialpadSelectorKind(resolveDialpadLines(twoSimTwoSipLines, deletedSipId))
        )
    }

    // =========================================================================
    // 1. Wrong lines / transport strictness
    // =========================================================================

    @Test
    fun sipNeedsLine_trueOnlyForSelectedModeSelectedSimSipLikeInput() {
        assertTrue(
            dialpadSipNeedsLine(DialpadCallButtonMode.SELECTED_LINE, sim1, isSipLikeInput = true)
        )
        assertFalse(
            dialpadSipNeedsLine(DialpadCallButtonMode.SIM_AND_SIP, sim1, isSipLikeInput = true)
        )
        assertFalse(
            dialpadSipNeedsLine(DialpadCallButtonMode.SELECTED_LINE, sim1, isSipLikeInput = false)
        )
        // Selected SIP (no selected SIM) never "needs line" for SIP-shaped input.
        assertFalse(
            dialpadSipNeedsLine(DialpadCallButtonMode.SELECTED_LINE, selectedSim = null, isSipLikeInput = true)
        )
    }

    @Test
    fun decideSingleCall_selectedSimEmailInput_opensSipOnlyMenuNeverCallsSim() {
        val input = inputFor("alice@acme.com", twoSimTwoSipLines, sim1Id)
        assertEquals(DialAction.OpenLineMenu(sipOnly = true), decideSingleCall(input))
    }

    @Test
    fun decideSingleCall_selectedSimSipUri_opensSipOnlyMenuNeverCallsSim() {
        val input = inputFor("sip:alice@acme.com", twoSimTwoSipLines, sim1Id)
        assertEquals(DialAction.OpenLineMenu(sipOnly = true), decideSingleCall(input))
    }

    @Test
    fun dualButtonState_selectedSimSipLike_cannotCallSimCanCallSip() {
        assertEquals(
            DualCallButtonState(canCallSim = false, canCallSip = true),
            dialpadDualCallButtonState(
                rawNumber = "alice@acme.com",
                lines = twoSimTwoSipLines,
                isSipLikeInput = true,
                isEmergencyNumber = false
            )
        )
    }

    @Test
    fun decideDualSipCall_twoEnabledSipsNoSelectedSip_asksForSipLine() {
        val input = inputFor(
            rawNumber = "alice@acme.com",
            lines = twoSimTwoSipLines,
            selectedLineId = sim1Id,
            callButtonMode = DialpadCallButtonMode.SIM_AND_SIP
        )
        val expectedAudio = DialAction.AskLine(
            number = "alice@acme.com",
            displayName = "alice@acme.com",
            filterKind = LineTransportKind.SIP,
            withVideo = false
        )
        val expectedVideo = DialAction.AskLine(
            number = "alice@acme.com",
            displayName = "alice@acme.com",
            filterKind = LineTransportKind.SIP,
            withVideo = true
        )
        assertEquals(expectedAudio, decideDualSipCall(input, withVideo = false))
        assertEquals(expectedVideo, decideDualSipCall(input, withVideo = true))
    }

    @Test
    fun decideDualSimCall_selectedSipPlainTwoSims_asksForSimNeverSipFallback() {
        val input = inputFor(
            rawNumber = "200",
            lines = twoSimTwoSipLines,
            selectedLineId = sip1Id,
            callButtonMode = DialpadCallButtonMode.SIM_AND_SIP
        )
        assertEquals(
            DialAction.AskLine(
                number = "200",
                displayName = "200",
                filterKind = LineTransportKind.SIM,
                withVideo = false
            ),
            decideDualSimCall(input)
        )
    }

    @Test
    fun decideSingleCall_selectedSim1Plain_placesCallOnSim1NeverSim2() {
        val input = inputFor("200", twoSimTwoSipLines, sim1Id)
        assertEquals(
            DialAction.PlaceCall(number = "200", lineId = sim1Id, displayName = "200", withVideo = false),
            decideSingleCall(input)
        )
    }

    @Test
    fun decideDualSimCall_selectedSim1Plain_placesCallOnSim1NeverSim2() {
        val input = inputFor(
            rawNumber = "200",
            lines = twoSimTwoSipLines,
            selectedLineId = sim1Id,
            callButtonMode = DialpadCallButtonMode.SIM_AND_SIP
        )
        assertEquals(
            DialAction.PlaceCall(number = "200", lineId = sim1Id, displayName = "200", withVideo = false),
            decideDualSimCall(input)
        )
    }

    // =========================================================================
    // 2. Missing SIM
    // =========================================================================

    @Test
    fun missingSim_selectedSipPlain_selectorSipFlavorSipLineAndSipAvButtons() {
        val resolved = resolveDialpadLines(noSimOneSipLines, sip1Id)
        assertEquals(DialpadSelectorKind.SIP, dialpadSelectorKind(resolved))
        assertEquals(
            DialpadSingleButtonState(
                flavor = DialpadSingleButtonFlavor.SIP_LINE,
                actionKind = DialpadSingleButtonActionKind.PLACE_CALL,
                canPlace = true,
                askOnDial = false,
                sipNeedsLine = false,
                showSipAudioVideoButtons = true
            ),
            singleStateFor("200", noSimOneSipLines, sip1Id)
        )
        val input = inputFor("200", noSimOneSipLines, sip1Id)
        assertEquals(
            DialAction.PlaceCall(number = "200", lineId = sip1Id, displayName = "200", withVideo = false),
            decideSelectedSipCall(input, withVideo = false)
        )
    }

    @Test
    fun decideSelectedSipCall_propagatesWithVideoForPlaceAndAsk() {
        val placeInput = inputFor("200", twoSimTwoSipLines, sip1Id)
        assertEquals(
            DialAction.PlaceCall(number = "200", lineId = sip1Id, displayName = "200", withVideo = true),
            decideSelectedSipCall(placeInput, withVideo = true)
        )

        val askInput = inputFor(
            rawNumber = "200",
            lines = twoSimTwoSipLines,
            selectedLineId = sip1Id,
            listTapBehavior = ListTapBehavior.ALWAYS_ASK,
            sessionPickedLine = false
        )
        assertEquals(
            DialAction.AskLine(
                number = "200",
                displayName = "200",
                filterKind = LineTransportKind.SIP,
                withVideo = true
            ),
            decideSelectedSipCall(askInput, withVideo = true)
        )
    }

    @Test
    fun missingSim_emergencyForced_dualSimEnabledAndPlacesEmergencyWithNullLine() {
        assertEquals(
            DualCallButtonState(canCallSim = true, canCallSip = true),
            dialpadDualCallButtonState(
                rawNumber = "112",
                lines = noSimOneSipLines,
                isSipLikeInput = false,
                isEmergencyNumber = true
            )
        )
        val input = inputFor(
            rawNumber = "112",
            lines = noSimOneSipLines,
            selectedLineId = sip1Id,
            callButtonMode = DialpadCallButtonMode.SIM_AND_SIP,
            forceEmergencyViaSim = true
        )
        assertEquals(
            DialAction.PlaceCall(number = "112", lineId = null, displayName = "112", withVideo = false),
            decideDualSimCall(input)
        )
    }

    @Test
    fun missingSim_nonEmergency_dualSimDisabledAndDualSimDecisionIsNone() {
        // forceEmergencyViaSim alone must not enable the SIM button for a
        // non-emergency number on a SIM-less phone.
        assertEquals(
            DualCallButtonState(canCallSim = false, canCallSip = true),
            dialpadDualCallButtonState(
                rawNumber = "200",
                lines = noSimOneSipLines,
                isSipLikeInput = false,
                isEmergencyNumber = false
            )
        )
        val input = inputFor(
            rawNumber = "200",
            lines = noSimOneSipLines,
            selectedLineId = sip1Id,
            callButtonMode = DialpadCallButtonMode.SIM_AND_SIP,
            forceEmergencyViaSim = true
        )
        assertEquals(DialAction.None, decideDualSimCall(input))
    }

    @Test
    fun dualSimButton_emergencyNumber_enabledButtonAlwaysActs() {
        // #784 review: no SIM + emergency-via-SIM off left an enabled button whose tap did nothing.
        val noLines = AvailableLinesSnapshot(sims = emptyList(), sips = emptyList())
        for (lines in listOf(noLines, noSimOneSipLines, oneSimOneSipLines)) {
            for (force in listOf(true, false)) {
                val input = inputFor(
                    rawNumber = "112",
                    lines = lines,
                    selectedLineId = null,
                    callButtonMode = DialpadCallButtonMode.SIM_AND_SIP,
                    forceEmergencyViaSim = force
                )
                val state = dialpadDualCallButtonState(
                    rawNumber = "112",
                    lines = lines,
                    isSipLikeInput = false,
                    isEmergencyNumber = true
                )
                val case = "sims=${lines.sims.size} sips=${lines.sips.size} force=$force"
                assertTrue(case, state.canCallSim)
                assertTrue(case, decideDualSimCall(input) != DialAction.None)
            }
        }
        // With the setting off the router gets no line and answers with a reason.
        assertEquals(
            DialAction.PlaceCall(number = "112", lineId = null, displayName = "112", withVideo = false),
            decideDualSimCall(
                inputFor(
                    rawNumber = "112",
                    lines = noLines,
                    selectedLineId = null,
                    callButtonMode = DialpadCallButtonMode.SIM_AND_SIP,
                    forceEmergencyViaSim = false
                )
            )
        )
    }

    @Test
    fun decideDualSimCall_emergencyForcedWithSingleUnselectedSim_placesWithNullLineId_preservedQuirk() {
        // Preserved from the old dual SIM handler: the emergency branch used
        // selectedSim?.id (here null, a SIP is selected) before the
        // "single SIM" branch, so the sole SIM's id is not substituted.
        val input = inputFor(
            rawNumber = "112",
            lines = oneSimOneSipLines,
            selectedLineId = sip1Id,
            callButtonMode = DialpadCallButtonMode.SIM_AND_SIP,
            forceEmergencyViaSim = true
        )
        assertEquals(
            DialAction.PlaceCall(number = "112", lineId = null, displayName = "112", withVideo = false),
            decideDualSimCall(input)
        )
    }

    // =========================================================================
    // 3. SIP-only
    // =========================================================================

    @Test
    fun sipOnlyNoSelection_plainNumber_singleOpensGeneralMenu() {
        val input = inputFor("200", noSimTwoSipLines, selectedLineId = null)
        assertEquals(DialAction.OpenLineMenu(sipOnly = false), decideSingleCall(input))
    }

    @Test
    fun sipOnlyNoSelection_sipLike_singleOpensSipOnlyMenu() {
        val input = inputFor("alice@acme.com", noSimTwoSipLines, selectedLineId = null)
        assertEquals(DialAction.OpenLineMenu(sipOnly = true), decideSingleCall(input))
    }

    @Test
    fun sipOnlyDual_singleEnabledSip_alwaysAskNotPicked_placesCallOnOnlySip() {
        val input = inputFor(
            rawNumber = "200",
            lines = noSimOneSipLines,
            selectedLineId = null,
            callButtonMode = DialpadCallButtonMode.SIM_AND_SIP,
            listTapBehavior = ListTapBehavior.ALWAYS_ASK,
            sessionPickedLine = false
        )
        assertEquals(
            DialAction.PlaceCall(number = "200", lineId = sip1Id, displayName = "200", withVideo = false),
            decideDualSipCall(input, withVideo = false)
        )
        assertEquals(
            DialAction.PlaceCall(number = "200", lineId = sip1Id, displayName = "200", withVideo = true),
            decideDualSipCall(input, withVideo = true)
        )
    }

    @Test
    fun sipOnlyDual_twoSipsSelectedAlwaysAskNotPicked_asksForSip() {
        val input = inputFor(
            rawNumber = "200",
            lines = noSimTwoSipLines,
            selectedLineId = sip1Id,
            callButtonMode = DialpadCallButtonMode.SIM_AND_SIP,
            listTapBehavior = ListTapBehavior.ALWAYS_ASK,
            sessionPickedLine = false
        )
        assertEquals(
            DialAction.AskLine(
                number = "200",
                displayName = "200",
                filterKind = LineTransportKind.SIP,
                withVideo = false
            ),
            decideDualSipCall(input, withVideo = false)
        )
    }

    @Test
    fun sipOnlyDual_twoSipsSelectedAlwaysAskPicked_placesCallOnSelectedSip() {
        val input = inputFor(
            rawNumber = "200",
            lines = noSimTwoSipLines,
            selectedLineId = sip1Id,
            callButtonMode = DialpadCallButtonMode.SIM_AND_SIP,
            listTapBehavior = ListTapBehavior.ALWAYS_ASK,
            sessionPickedLine = true
        )
        assertEquals(
            DialAction.PlaceCall(number = "200", lineId = sip1Id, displayName = "200", withVideo = false),
            decideDualSipCall(input, withVideo = false)
        )
    }

    @Test
    fun decideDualSipCall_noEnabledSips_returnsNone() {
        val lines = AvailableLinesSnapshot(sims = listOf(sim1), sips = listOf(sip1Disabled))
        val input = inputFor(
            rawNumber = "200",
            lines = lines,
            selectedLineId = sim1Id,
            callButtonMode = DialpadCallButtonMode.SIM_AND_SIP
        )
        assertEquals(DialAction.None, decideDualSipCall(input, withVideo = false))
    }

    @Test
    fun decideDualSipCall_emergencyForcedAlwaysAskTwoSipsSelected_asksForSip_preservedQuirk() {
        // Preserved: the dual SIP handler's ask condition is the raw
        // ALWAYS_ASK/sessionPicked test; emergency-forcing does not suppress
        // it the way the single-button askOnDial does.
        val input = inputFor(
            rawNumber = "112",
            lines = twoSimTwoSipLines,
            selectedLineId = sip1Id,
            callButtonMode = DialpadCallButtonMode.SIM_AND_SIP,
            listTapBehavior = ListTapBehavior.ALWAYS_ASK,
            sessionPickedLine = false,
            forceEmergencyViaSim = true
        )
        assertEquals(
            DialAction.AskLine(
                number = "112",
                displayName = "112",
                filterKind = LineTransportKind.SIP,
                withVideo = false
            ),
            decideDualSipCall(input, withVideo = false)
        )
    }

    // =========================================================================
    // 4. Stale target
    // =========================================================================

    @Test
    fun staleSim_singleCallNonEmergencyPlain_opensGeneralMenu() {
        val input = inputFor("200", twoSimTwoSipLines, deletedSimId)
        assertEquals(DialAction.OpenLineMenu(sipOnly = false), decideSingleCall(input))
    }

    @Test
    fun staleSim_dualSimCall_asksForSimNeverStaleOrOtherSim() {
        val input = inputFor(
            rawNumber = "200",
            lines = twoSimTwoSipLines,
            selectedLineId = deletedSimId,
            callButtonMode = DialpadCallButtonMode.SIM_AND_SIP
        )
        assertEquals(
            DialAction.AskLine(
                number = "200",
                displayName = "200",
                filterKind = LineTransportKind.SIM,
                withVideo = false
            ),
            decideDualSimCall(input)
        )
    }

    @Test
    fun staleSip_dualSipCall_asksForSip() {
        val input = inputFor(
            rawNumber = "200",
            lines = oneSimTwoSipLines,
            selectedLineId = deletedSipId,
            callButtonMode = DialpadCallButtonMode.SIM_AND_SIP
        )
        assertEquals(
            DialAction.AskLine(
                number = "200",
                displayName = "200",
                filterKind = LineTransportKind.SIP,
                withVideo = false
            ),
            decideDualSipCall(input, withVideo = false)
        )
    }

    @Test
    fun staleSim_emergencyForced_singlePlacesEmergencyWithNullLineNeverStaleSimId() {
        val input = inputFor(
            rawNumber = "112",
            lines = twoSimTwoSipLines,
            selectedLineId = deletedSimId,
            forceEmergencyViaSim = true
        )
        val action = decideSingleCall(input)
        assertEquals(
            DialAction.PlaceCall(number = "112", lineId = null, displayName = "112", withVideo = false),
            action
        )
        assertNull((action as DialAction.PlaceCall).lineId)
    }

    @Test
    fun staleSip_emergencyForced_singlePlacesEmergencyWithNullLineNeverStaleSipId() {
        val input = inputFor(
            rawNumber = "112",
            lines = oneSimTwoSipLines,
            selectedLineId = deletedSipId,
            forceEmergencyViaSim = true
        )
        val action = decideSingleCall(input)
        assertEquals(
            DialAction.PlaceCall(number = "112", lineId = null, displayName = "112", withVideo = false),
            action
        )
        assertNull((action as DialAction.PlaceCall).lineId)
    }

    @Test
    fun blankAndWhitespace_everyDecideReturnsNone() {
        for (raw in listOf("", "   ")) {
            val input = inputFor(raw, twoSimTwoSipLines, sim1Id)
            assertEquals("decideSingleCall blank='$raw'", DialAction.None, decideSingleCall(input))
            assertEquals("decideSelectedSipCall blank='$raw'", DialAction.None, decideSelectedSipCall(input, withVideo = true))
            assertEquals("decideDualSipCall blank='$raw'", DialAction.None, decideDualSipCall(input, withVideo = true))
            assertEquals("decideDualSimCall blank='$raw'", DialAction.None, decideDualSimCall(input))
            assertEquals("decideKeyboardGoCall blank='$raw'", DialAction.None, decideKeyboardGoCall(input))
        }
    }

    // =========================================================================
    // 5. Emergency
    // =========================================================================

    @Test
    fun emergencyOverride_requiresEmergencyForceAndSelectedSip() {
        assertTrue(showDialpadEmergencyOverride(isEmergencyNumber = true, forceEmergencyViaSim = true, selectedSip = sip1))
        assertFalse(showDialpadEmergencyOverride(isEmergencyNumber = true, forceEmergencyViaSim = false, selectedSip = sip1))
        assertFalse(showDialpadEmergencyOverride(isEmergencyNumber = false, forceEmergencyViaSim = true, selectedSip = sip1))
        assertFalse(showDialpadEmergencyOverride(isEmergencyNumber = true, forceEmergencyViaSim = true, selectedSip = null))
    }

    @Test
    fun emergencyForcedSelectedSip_singleStateEmergencyFlavorHidesSipAvAndPlacesWithNullLine() {
        assertTrue(showDialpadEmergencyOverride(isEmergencyNumber = true, forceEmergencyViaSim = true, selectedSip = sip1))
        assertEquals(
            DialpadSingleButtonState(
                flavor = DialpadSingleButtonFlavor.EMERGENCY,
                actionKind = DialpadSingleButtonActionKind.PLACE_CALL,
                canPlace = true,
                askOnDial = false,
                sipNeedsLine = false,
                showSipAudioVideoButtons = false
            ),
            singleStateFor("112", twoSimTwoSipLines, sip1Id, forceEmergencyViaSim = true)
        )
        val input = inputFor("112", twoSimTwoSipLines, sip1Id, forceEmergencyViaSim = true)
        assertEquals(
            DialAction.PlaceCall(number = "112", lineId = null, displayName = "112", withVideo = false),
            decideSingleCall(input)
        )
    }

    @Test
    fun emergencyNotForcedSelectedSip_noOverrideHidesSipAvSipLineFlavorAndPlacesOnSip() {
        assertFalse(showDialpadEmergencyOverride(isEmergencyNumber = true, forceEmergencyViaSim = false, selectedSip = sip1))
        assertEquals(
            DialpadSingleButtonState(
                flavor = DialpadSingleButtonFlavor.SIP_LINE,
                actionKind = DialpadSingleButtonActionKind.PLACE_CALL,
                canPlace = true,
                askOnDial = false,
                sipNeedsLine = false,
                showSipAudioVideoButtons = false
            ),
            singleStateFor("112", twoSimTwoSipLines, sip1Id, forceEmergencyViaSim = false)
        )
        val input = inputFor("112", twoSimTwoSipLines, sip1Id, forceEmergencyViaSim = false)
        assertEquals(
            DialAction.PlaceCall(number = "112", lineId = sip1Id, displayName = "112", withVideo = false),
            decideSingleCall(input)
        )
    }

    @Test
    fun emergencyNotForcedSelectedSipAlwaysAsk_singleStateAskLineFlavor() {
        assertEquals(
            DialpadSingleButtonState(
                flavor = DialpadSingleButtonFlavor.ASK_LINE,
                actionKind = DialpadSingleButtonActionKind.ASK_LINE,
                canPlace = true,
                askOnDial = true,
                sipNeedsLine = false,
                showSipAudioVideoButtons = false
            ),
            singleStateFor(
                rawNumber = "112",
                lines = twoSimTwoSipLines,
                selectedLineId = sip1Id,
                listTapBehavior = ListTapBehavior.ALWAYS_ASK,
                sessionPickedLine = false,
                forceEmergencyViaSim = false
            )
        )
        val input = inputFor(
            rawNumber = "112",
            lines = twoSimTwoSipLines,
            selectedLineId = sip1Id,
            listTapBehavior = ListTapBehavior.ALWAYS_ASK,
            sessionPickedLine = false,
            forceEmergencyViaSim = false
        )
        assertEquals(
            DialAction.AskLine(number = "112", displayName = "112", filterKind = null, withVideo = false),
            decideSingleCall(input)
        )
    }

    @Test
    fun dialpadIsEmergency_extractsCandidateFromFormattedNumbers() {
        assertTrue(dialpadIsEmergency("112", emergencyDetector))
        assertTrue(dialpadIsEmergency("911", emergencyDetector))
        assertTrue(dialpadIsEmergency("9-1-1", emergencyDetector))
        assertTrue(dialpadIsEmergency(" 911 ", emergencyDetector))
        assertTrue(dialpadIsEmergency("sip:112@pbx.local", emergencyDetector))
        assertFalse(dialpadIsEmergency("200", emergencyDetector))
        assertFalse(dialpadIsEmergency("", emergencyDetector))
        assertFalse(dialpadIsEmergency("*101#", emergencyDetector))
    }

    // =========================================================================
    // 6. ALWAYS_ASK / sessionPicked
    // =========================================================================

    @Test
    fun alwaysAskSingle_plainNotPicked_asksWithNoTransportFilter() {
        val input = inputFor(
            rawNumber = "200",
            lines = twoSimTwoSipLines,
            selectedLineId = sim1Id,
            listTapBehavior = ListTapBehavior.ALWAYS_ASK,
            sessionPickedLine = false
        )
        assertEquals(
            DialAction.AskLine(number = "200", displayName = "200", filterKind = null, withVideo = false),
            decideSingleCall(input)
        )
    }

    @Test
    fun alwaysAskSingle_sipLikeSelectedSipNotPicked_asksForSip() {
        val input = inputFor(
            rawNumber = "alice@acme.com",
            lines = twoSimTwoSipLines,
            selectedLineId = sip1Id,
            listTapBehavior = ListTapBehavior.ALWAYS_ASK,
            sessionPickedLine = false
        )
        assertEquals(
            DialAction.AskLine(
                number = "alice@acme.com",
                displayName = "alice@acme.com",
                filterKind = LineTransportKind.SIP,
                withVideo = false
            ),
            decideSingleCall(input)
        )
    }

    @Test
    fun alwaysAskSingle_picked_placesCallOnSelectedSim() {
        val input = inputFor(
            rawNumber = "200",
            lines = twoSimTwoSipLines,
            selectedLineId = sim1Id,
            listTapBehavior = ListTapBehavior.ALWAYS_ASK,
            sessionPickedLine = true
        )
        assertEquals(
            DialAction.PlaceCall(number = "200", lineId = sim1Id, displayName = "200", withVideo = false),
            decideSingleCall(input)
        )
    }

    @Test
    fun alwaysAskSingle_picked_placesCallOnSelectedSipForSipLikeInput() {
        val input = inputFor(
            rawNumber = "alice@acme.com",
            lines = twoSimTwoSipLines,
            selectedLineId = sip1Id,
            listTapBehavior = ListTapBehavior.ALWAYS_ASK,
            sessionPickedLine = true
        )
        assertEquals(
            DialAction.PlaceCall(
                number = "alice@acme.com",
                lineId = sip1Id,
                displayName = "alice@acme.com",
                withVideo = false
            ),
            decideSingleCall(input)
        )
    }

    @Test
    fun smartRememberSingle_placesCallOnSelectedLine() {
        val simInput = inputFor(
            rawNumber = "200",
            lines = twoSimTwoSipLines,
            selectedLineId = sim1Id,
            listTapBehavior = ListTapBehavior.SMART_REMEMBER,
            sessionPickedLine = false
        )
        assertEquals(
            DialAction.PlaceCall(number = "200", lineId = sim1Id, displayName = "200", withVideo = false),
            decideSingleCall(simInput)
        )

        val sipInput = inputFor(
            rawNumber = "alice@acme.com",
            lines = twoSimTwoSipLines,
            selectedLineId = sip1Id,
            listTapBehavior = ListTapBehavior.SMART_REMEMBER,
            sessionPickedLine = false
        )
        assertEquals(
            DialAction.PlaceCall(
                number = "alice@acme.com",
                lineId = sip1Id,
                displayName = "alice@acme.com",
                withVideo = false
            ),
            decideSingleCall(sipInput)
        )
    }

    @Test
    fun askOnDial_truthTableIncludingEmergencySuppression() {
        assertTrue(
            dialpadAskOnDial(ListTapBehavior.ALWAYS_ASK, sessionPickedLine = false, isEmergencyForced = false)
        )
        assertFalse(
            dialpadAskOnDial(ListTapBehavior.ALWAYS_ASK, sessionPickedLine = true, isEmergencyForced = false)
        )
        assertFalse(
            dialpadAskOnDial(ListTapBehavior.ALWAYS_ASK, sessionPickedLine = false, isEmergencyForced = true)
        )
        assertFalse(
            dialpadAskOnDial(ListTapBehavior.SMART_REMEMBER, sessionPickedLine = false, isEmergencyForced = false)
        )
        assertFalse(
            dialpadAskOnDial(ListTapBehavior.ALWAYS_SELECTED_LINE, sessionPickedLine = false, isEmergencyForced = false)
        )
        assertFalse(
            dialpadAskOnDial(ListTapBehavior.ALWAYS_SELECTED_LINE, sessionPickedLine = false, isEmergencyForced = true)
        )
    }

    // =========================================================================
    // 7. Keyboard Go precedence (preserved quirks)
    // =========================================================================

    @Test
    fun keyboardGo_selectedSip_bypassesAlwaysAskNotPicked_preservedQuirk() {
        val input = inputFor(
            rawNumber = "200",
            lines = twoSimTwoSipLines,
            selectedLineId = sip1Id,
            listTapBehavior = ListTapBehavior.ALWAYS_ASK,
            sessionPickedLine = false
        )
        assertEquals(
            DialAction.PlaceCall(number = "200", lineId = sip1Id, displayName = "200", withVideo = false),
            decideKeyboardGoCall(input)
        )
    }

    @Test
    fun keyboardGo_emergencyForcedWithNoLine_usesSameRouterHandoffAsCallButton() {
        for (lines in listOf(twoSimTwoSipLines, AvailableLinesSnapshot(emptyList(), emptyList()))) {
            val input = inputFor(
                "112", lines, selectedLineId = null, forceEmergencyViaSim = true,
                listTapBehavior = ListTapBehavior.ALWAYS_ASK
            )
            val expected = DialAction.PlaceCall("112", null, "112", withVideo = false)
            assertEquals(expected, decideSingleCall(input))
            assertEquals(expected, decideDualSimCall(input))
            assertEquals(expected, decideKeyboardGoCall(input))
        }
    }

    @Test
    fun keyboardGo_emergencyForced_preservesOnlyAValidSimPreference() {
        for (selection in listOf(sip1Id, deletedSimId, sim2Id)) {
            val input = inputFor(
                "112", twoSimTwoSipLines, selection, forceEmergencyViaSim = true,
                listTapBehavior = ListTapBehavior.ALWAYS_ASK
            )
            val expected = DialAction.PlaceCall("112", selection.takeIf { it == sim2Id }, "112", false)
            assertEquals(expected, decideSingleCall(input))
            assertEquals(expected, decideKeyboardGoCall(input))
        }
    }

    @Test
    fun keyboardGo_emergencyNotForced_askEachTimeRespectsSessionPick() {
        for (selection in listOf(null, sip1Id, sim1Id)) {
            val input = inputFor(
                "112", twoSimTwoSipLines, selection, forceEmergencyViaSim = false,
                listTapBehavior = ListTapBehavior.ALWAYS_ASK
            )
            val ask = DialAction.AskLine("112", "112", filterKind = null, withVideo = false)
            assertEquals(ask, decideSingleCall(input))
            assertEquals(ask.copy(filterKind = LineTransportKind.SIM), decideDualSimCall(input))
            assertEquals(ask, decideKeyboardGoCall(input))
            if (selection != null) {
                val picked = input.copy(sessionPickedLine = true)
                val expected = DialAction.PlaceCall("112", selection, "112", false)
                assertEquals(expected, decideSingleCall(picked))
                assertEquals(expected, decideKeyboardGoCall(picked))
            }
        }
    }

    @Test
    fun keyboardGo_selectedSimSipLikeSingleEnabledSip_placesCallOnThatSip() {
        val lines = AvailableLinesSnapshot(sims = listOf(sim1), sips = listOf(sip1, sip2Disabled))
        val input = inputFor("alice@acme.com", lines, sim1Id)
        assertEquals(
            DialAction.PlaceCall(
                number = "alice@acme.com",
                lineId = sip1Id,
                displayName = "alice@acme.com",
                withVideo = false
            ),
            decideKeyboardGoCall(input)
        )
    }

    @Test
    fun keyboardGo_selectedSimSipLikeTwoEnabledSips_asksForSip() {
        val input = inputFor("alice@acme.com", oneSimTwoSipLines, sim1Id)
        assertEquals(
            DialAction.AskLine(
                number = "alice@acme.com",
                displayName = "alice@acme.com",
                filterKind = LineTransportKind.SIP,
                withVideo = false
            ),
            decideKeyboardGoCall(input)
        )
    }

    @Test
    fun keyboardGo_selectedSimPlain_placesCallOnSim() {
        val input = inputFor("200", twoSimTwoSipLines, sim1Id)
        assertEquals(
            DialAction.PlaceCall(number = "200", lineId = sim1Id, displayName = "200", withVideo = false),
            decideKeyboardGoCall(input)
        )
    }

    @Test
    fun keyboardGo_nothingSelectedPlain_asksWithNoFilter() {
        val input = inputFor("200", twoSimTwoSipLines, selectedLineId = null)
        assertEquals(
            DialAction.AskLine(number = "200", displayName = "200", filterKind = null, withVideo = false),
            decideKeyboardGoCall(input)
        )
    }

    @Test
    fun keyboardGo_neverRequestsVideo() {
        val actions = listOf(
            decideKeyboardGoCall(inputFor("200", twoSimTwoSipLines, sip1Id)),
            decideKeyboardGoCall(inputFor("alice@acme.com", oneSimTwoSipLines, sim1Id)),
            decideKeyboardGoCall(inputFor("200", twoSimTwoSipLines, sim1Id)),
            decideKeyboardGoCall(inputFor("200", twoSimTwoSipLines, selectedLineId = null))
        )
        for (action in actions) {
            when (action) {
                is DialAction.PlaceCall -> assertFalse(action.withVideo)
                is DialAction.AskLine -> assertFalse(action.withVideo)
                else -> throw AssertionError("Expected PlaceCall/AskLine from keyboard Go, was $action")
            }
        }
    }

    // =========================================================================
    // 8. URI seed-only (decision side; state side is in DialpadStateRegressionTest)
    // =========================================================================

    @Test
    fun seededSipUri_selectedSim_singleOpensSipOnlyMenuNotACall() {
        val seeded = DialpadInput.seeded("sip:alice@acme.com")
        assertEquals("sip:alice@acme.com", seeded)
        val input = inputFor(seeded, twoSimTwoSipLines, sim1Id)
        assertEquals(DialAction.OpenLineMenu(sipOnly = true), decideSingleCall(input))
    }

    @Test
    fun seededPlainNumber_stateVerbatimAndCallOnlyWhenDecideInvoked() {
        // State-level assertion: seeding only pre-fills the field; no call
        // happens until a decide function is explicitly invoked.
        val seeded = DialpadInput.seeded("200")
        assertEquals("200", seeded)

        val input = inputFor(seeded, twoSimTwoSipLines, sim1Id)
        assertEquals(
            DialAction.PlaceCall(number = "200", lineId = sim1Id, displayName = "200", withVideo = false),
            decideSingleCall(input)
        )
    }

    @Test
    fun decideSingleCall_trimsWhitespaceAndUsesTrimmedDisplayName() {
        val input = inputFor("  200  ", twoSimTwoSipLines, sim1Id)
        assertEquals(
            DialAction.PlaceCall(number = "200", lineId = sim1Id, displayName = "200", withVideo = false),
            decideSingleCall(input)
        )
    }

    @Test
    fun decideDualSimCall_singleSimUnselected_placesCallOnOnlySim() {
        val input = inputFor(
            rawNumber = "200",
            lines = oneSimOneSipLines,
            selectedLineId = null,
            callButtonMode = DialpadCallButtonMode.SIM_AND_SIP
        )
        assertEquals(
            DialAction.PlaceCall(number = "200", lineId = sim1Id, displayName = "200", withVideo = false),
            decideDualSimCall(input)
        )
    }

    @Test
    fun decideDualSimCall_alwaysAskNotPickedAsksPickedPlacesOnSelectedSim() {
        val askInput = inputFor(
            rawNumber = "200",
            lines = twoSimTwoSipLines,
            selectedLineId = sim1Id,
            callButtonMode = DialpadCallButtonMode.SIM_AND_SIP,
            listTapBehavior = ListTapBehavior.ALWAYS_ASK,
            sessionPickedLine = false
        )
        assertEquals(
            DialAction.AskLine(
                number = "200",
                displayName = "200",
                filterKind = LineTransportKind.SIM,
                withVideo = false
            ),
            decideDualSimCall(askInput)
        )

        val pickedInput = inputFor(
            rawNumber = "200",
            lines = twoSimTwoSipLines,
            selectedLineId = sim1Id,
            callButtonMode = DialpadCallButtonMode.SIM_AND_SIP,
            listTapBehavior = ListTapBehavior.ALWAYS_ASK,
            sessionPickedLine = true
        )
        assertEquals(
            DialAction.PlaceCall(number = "200", lineId = sim1Id, displayName = "200", withVideo = false),
            decideDualSimCall(pickedInput)
        )
    }

    // =========================================================================
    // 10. Resolved SIP preview gating
    // =========================================================================

    @Test
    fun preview_selectedSipBareName_resolvesToSipUriAtSelectedDomain() {
        val preview = dialpadResolvedPreviewToShow(
            number = "doug",
            callButtonMode = DialpadCallButtonMode.SELECTED_LINE,
            selectedSip = sip1,
            enabledSips = listOf(sip1, sip2),
            isSipLikeInput = true,
            isEmergencyForced = false
        )
        assertEquals(
            SipTarget.Result.Resolved(
                uri = "sip:doug@pbx.local",
                user = "doug",
                domain = "pbx.local",
                expandedLocalDomain = true
            ),
            preview
        )
    }

    @Test
    fun preview_emergencyForced_suppressesPreview() {
        assertNull(
            dialpadResolvedPreviewToShow(
                number = "doug",
                callButtonMode = DialpadCallButtonMode.SELECTED_LINE,
                selectedSip = sip1,
                enabledSips = listOf(sip1, sip2),
                isSipLikeInput = true,
                isEmergencyForced = true
            )
        )
    }

    @Test
    fun preview_noSelectedSipSingleEnabledSip_selectedLineMode_hidesPreview() {
        assertNull(
            dialpadResolvedPreviewToShow(
                number = "doug",
                callButtonMode = DialpadCallButtonMode.SELECTED_LINE,
                selectedSip = null,
                enabledSips = listOf(sip1),
                isSipLikeInput = true,
                isEmergencyForced = false
            )
        )
    }

    @Test
    fun preview_noSelectedSipSingleEnabledSip_dualModeSipLike_showsPreview() {
        // Fully-qualified SIP-like input still resolves to a different uri
        // (the sip: scheme is added), so a preview is shown in dual mode.
        val qualified = dialpadResolvedPreviewToShow(
            number = "alice@acme.com",
            callButtonMode = DialpadCallButtonMode.SIM_AND_SIP,
            selectedSip = null,
            enabledSips = listOf(sip1),
            isSipLikeInput = true,
            isEmergencyForced = false
        )
        assertEquals("sip:alice@acme.com", qualified?.uri)

        val bareName = dialpadResolvedPreviewToShow(
            number = "doug",
            callButtonMode = DialpadCallButtonMode.SIM_AND_SIP,
            selectedSip = null,
            enabledSips = listOf(sip1),
            isSipLikeInput = true,
            isEmergencyForced = false
        )
        assertEquals("sip:doug@pbx.local", bareName?.uri)
    }

    @Test
    fun preview_blankNumber_isNull() {
        assertNull(
            dialpadResolvedPreviewToShow(
                number = "",
                callButtonMode = DialpadCallButtonMode.SELECTED_LINE,
                selectedSip = sip1,
                enabledSips = listOf(sip1),
                isSipLikeInput = false,
                isEmergencyForced = false
            )
        )
        assertNull(
            dialpadResolvedPreviewToShow(
                number = "   ",
                callButtonMode = DialpadCallButtonMode.SELECTED_LINE,
                selectedSip = sip1,
                enabledSips = listOf(sip1),
                isSipLikeInput = false,
                isEmergencyForced = false
            )
        )
    }

    @Test
    fun preview_resolvedUriEqualToTrimmedInput_isNull() {
        assertNull(
            dialpadResolvedPreviewToShow(
                number = "sip:alice@acme.com",
                callButtonMode = DialpadCallButtonMode.SELECTED_LINE,
                selectedSip = sip1,
                enabledSips = listOf(sip1),
                isSipLikeInput = true,
                isEmergencyForced = false
            )
        )
    }

    @Test
    fun preview_noSelectedSipTwoEnabledSips_dualMode_isNull() {
        // No preview candidate: with no selected SIP and two enabled SIPs
        // there is no single domain to resolve against.
        assertNull(
            dialpadResolvedPreviewToShow(
                number = "doug",
                callButtonMode = DialpadCallButtonMode.SIM_AND_SIP,
                selectedSip = null,
                enabledSips = listOf(sip1, sip2),
                isSipLikeInput = true,
                isEmergencyForced = false
            )
        )
    }

    @Test
    fun preview_selectedSipPlainNumber_showsExpandedPreview() {
        val preview = dialpadResolvedPreviewToShow(
            number = "200",
            callButtonMode = DialpadCallButtonMode.SELECTED_LINE,
            selectedSip = sip1,
            enabledSips = listOf(sip1),
            isSipLikeInput = false,
            isEmergencyForced = false
        )
        assertEquals("sip:200@pbx.local", preview?.uri)
    }

    // =========================================================================
    // 11. Line-menu model
    // =========================================================================

    @Test
    fun lineMenu_sipOnlyTrueWithSips_showsSipSectionOnly() {
        assertEquals(
            DialpadLineMenuModel(
                showSimSection = false,
                showDivider = false,
                showSipSection = true,
                emptyMessage = null
            ),
            dialpadLineMenuModel(sipOnly = true, lines = twoSimTwoSipLines)
        )
    }

    @Test
    fun lineMenu_sipOnlyTrueNoEnabledSip_sipUriNeedsSipLineMessage() {
        val lines = AvailableLinesSnapshot(sims = listOf(sim1), sips = listOf(sip1Disabled))
        assertEquals(
            DialpadLineMenuModel(
                showSimSection = false,
                showDivider = false,
                showSipSection = false,
                emptyMessage = DialpadLineMenuEmptyMessage.SIP_URI_NEEDS_SIP_LINE
            ),
            dialpadLineMenuModel(sipOnly = true, lines = lines)
        )
    }

    @Test
    fun lineMenu_sipOnlyFalseNoLines_noLinesAvailableMessage() {
        val lines = AvailableLinesSnapshot(sims = emptyList(), sips = emptyList())
        assertEquals(
            DialpadLineMenuModel(
                showSimSection = false,
                showDivider = false,
                showSipSection = false,
                emptyMessage = DialpadLineMenuEmptyMessage.NO_LINES_AVAILABLE
            ),
            dialpadLineMenuModel(sipOnly = false, lines = lines)
        )
    }

    @Test
    fun lineMenu_sipOnlyFalseSimsOnly_showsSimSectionOnlyNoMessage() {
        assertEquals(
            DialpadLineMenuModel(
                showSimSection = true,
                showDivider = false,
                showSipSection = false,
                emptyMessage = null
            ),
            dialpadLineMenuModel(sipOnly = false, lines = twoSimOneSipLines.copy(sips = emptyList()))
        )
    }

    @Test
    fun lineMenu_sipOnlyFalseBothTransports_showsDivider() {
        assertEquals(
            DialpadLineMenuModel(
                showSimSection = true,
                showDivider = true,
                showSipSection = true,
                emptyMessage = null
            ),
            dialpadLineMenuModel(sipOnly = false, lines = twoSimTwoSipLines)
        )
    }

    @Test
    fun lineMenu_sipOnlyFalseSipsOnly_showsSipSectionOnlyNoMessage() {
        assertEquals(
            DialpadLineMenuModel(
                showSimSection = false,
                showDivider = false,
                showSipSection = true,
                emptyMessage = null
            ),
            dialpadLineMenuModel(sipOnly = false, lines = noSimTwoSipLines)
        )
    }

    // =========================================================================
    // 12. Dual SIM button label
    // =========================================================================

    @Test
    fun dualSimLabel_emergencyForced_isEmergencyCallEvenWithSingleSim() {
        assertEquals(
            DialpadSimButtonLabel.EmergencyCall,
            dialpadSimButtonLabel(
                lines = oneSimOneSipLines,
                selectedSim = sim1,
                listTapBehavior = ListTapBehavior.SMART_REMEMBER,
                isEmergencyForced = true
            )
        )
        assertEquals(
            DialpadSimButtonLabel.EmergencyCall,
            dialpadSimButtonLabel(
                lines = twoSimTwoSipLines,
                selectedSim = sim1,
                listTapBehavior = ListTapBehavior.ALWAYS_ASK,
                isEmergencyForced = true
            )
        )
        assertEquals(
            DialpadSimButtonLabel.EmergencyCall,
            dialpadSimButtonLabel(
                lines = noSimOneSipLines,
                selectedSim = null,
                listTapBehavior = ListTapBehavior.SMART_REMEMBER,
                isEmergencyForced = true
            )
        )
    }

    @Test
    fun dualSimLabel_singleSim_isSpecificLabel() {
        assertEquals(
            DialpadSimButtonLabel.Specific(label = "Personal"),
            dialpadSimButtonLabel(
                lines = oneSimOneSipLines,
                selectedSim = null,
                listTapBehavior = ListTapBehavior.SMART_REMEMBER,
                isEmergencyForced = false
            )
        )
    }

    @Test
    fun dualSimLabel_twoSimsSelectedSimSmartRemember_isSpecificLabel() {
        assertEquals(
            DialpadSimButtonLabel.Specific(label = "Work"),
            dialpadSimButtonLabel(
                lines = twoSimTwoSipLines,
                selectedSim = sim2,
                listTapBehavior = ListTapBehavior.SMART_REMEMBER,
                isEmergencyForced = false
            )
        )
    }

    @Test
    fun dualSimLabel_twoSimsSelectedSimAlwaysAsk_isGenericCallViaSim_preservedQuirk() {
        // Preserved quirk: the label rule has no sessionPickedLine input, so
        // ALWAYS_ASK always falls back to the generic label here, even
        // though decideDualSimCall would place the call once a line is picked.
        assertEquals(
            DialpadSimButtonLabel.GenericCallViaSim,
            dialpadSimButtonLabel(
                lines = twoSimTwoSipLines,
                selectedSim = sim1,
                listTapBehavior = ListTapBehavior.ALWAYS_ASK,
                isEmergencyForced = false
            )
        )
    }

    @Test
    fun dualSimLabel_twoSimsNoSelection_isGenericCallViaSim() {
        assertEquals(
            DialpadSimButtonLabel.GenericCallViaSim,
            dialpadSimButtonLabel(
                lines = twoSimTwoSipLines,
                selectedSim = null,
                listTapBehavior = ListTapBehavior.SMART_REMEMBER,
                isEmergencyForced = false
            )
        )
    }

    // =========================================================================
    // 13. T9 / display name
    // =========================================================================

    @Test
    fun quickContactMatches_singleDigitOrEmpty_returnsEmpty() {
        val contacts = listOf(bob, carol, dave)
        assertEquals(emptyList<DeviceContact>(), quickContactMatches("2", contacts))
        assertEquals(emptyList<DeviceContact>(), quickContactMatches("", contacts))
        assertEquals(emptyList<DeviceContact>(), quickContactMatches("+2", contacts))
    }

    @Test
    fun quickContactMatches_lettersInNumber_returnsEmpty() {
        val contacts = listOf(bob, carol, dave)
        assertEquals(emptyList<DeviceContact>(), quickContactMatches("bob", contacts))
        assertEquals(emptyList<DeviceContact>(), quickContactMatches("202a", contacts))
    }

    @Test
    fun quickContactMatches_matchesByContactDigitsOnly() {
        val contacts = listOf(bob, carol, dave)
        assertEquals(listOf(carol), quickContactMatches("2025550102", contacts))
        assertEquals(listOf(bob, carol), quickContactMatches("2025", contacts))
    }

    @Test
    fun quickContactMatches_matchesByT9Name() {
        val contacts = listOf(bob, carol, dave)
        // Bob -> 262, Dave -> 3283 on a T9 keypad; neither query is a
        // substring of any contact's digitsOnly.
        assertEquals(listOf(bob), quickContactMatches("262", contacts))
        assertEquals(listOf(dave), quickContactMatches("3283", contacts))
    }

    @Test
    fun quickContactMatches_capsAtTwoInContactOrderByDefault() {
        // Bob, Carol and Eve all contain "20" in digitsOnly; the default
        // cap keeps only the first two, in contact order.
        assertEquals(listOf(bob, carol), quickContactMatches("20", listOf(bob, carol, eve)))
    }

    @Test
    fun quickContactMatches_limitParameterOverridesDefaultCap() {
        val contacts = listOf(bob, carol, eve)
        assertEquals(listOf(bob), quickContactMatches("20", contacts, 1))
        assertEquals(contacts, quickContactMatches("20", contacts, 3))
        assertEquals(emptyList<DeviceContact>(), quickContactMatches("20", contacts, 0))
    }

    @Test
    fun quickContactMatches_plusPrefixedDigitsMatchByDigitsOnly() {
        val alice = DeviceContact(id = "contact_alice", name = "Alice", number = "12025550101")
        assertEquals(listOf(alice), quickContactMatches("+12025550101", listOf(alice, bob)))
    }

    @Test
    fun quickContactMatches_internationalStoredMatchesNationalTyped() {
        // Contact stored "+44 7400 123456" found when user types "07400123456" (UK),
        // same for Australia (+61/0400) and India (+91/098765). Unformatted digits:
        // searchDigits(dialpadOnly=true) rejects spaces, so spaced input is a
        // rejection control, not a match.
        val uk = DeviceContact(id = "contact_uk", name = "UK", number = "+44 7400 123456")
        val au = DeviceContact(id = "contact_au", name = "AU", number = "+61 400 000 000")
        val india = DeviceContact(id = "contact_in", name = "IN", number = "+91 98765 43210")
        assertEquals(listOf(uk), quickContactMatches("07400123456", listOf(uk, bob)))
        assertEquals(listOf(au), quickContactMatches("0400000000", listOf(au, bob)))
        assertEquals(listOf(india), quickContactMatches("09876543210", listOf(india, bob)))
        // Without the trunk zero also matches.
        assertEquals(listOf(uk), quickContactMatches("7400123456", listOf(uk, bob)))
        // Spaced dialpad input is rejected by searchDigits(dialpadOnly=true).
        assertEquals(emptyList<DeviceContact>(), quickContactMatches("07400 123456", listOf(uk)))
    }

    @Test
    fun quickContactMatches_storedTrunkZeroMatchesShortTypedQuery() {
        // Stored "07123456" (nationalDigits strips stored leading 0 -> "7123456")
        // is found when user types "07" (nationalDigits keeps "07", length 2).
        // Literal fallback contact.digitsOnly.contains(query) catches this because
        // normalization stripped the stored zero but kept the query's.
        val stored = DeviceContact(id = "contact_stored", name = "Stored", number = "07123456")
        assertEquals(listOf(stored), quickContactMatches("07", listOf(stored, bob)))
    }

    @Test
    fun quickContactMatches_shortQuery_doesNotOverMatch() {
        // Two-digit "07" must not become "7" and match any number with a 7.
        val sevens = DeviceContact(id = "contact_sevens", name = "Sevens", number = "777777")
        assertEquals(emptyList<DeviceContact>(), quickContactMatches("07", listOf(sevens, bob)))
        // "00" must not become "0" and match any number with a 0.
        assertEquals(emptyList<DeviceContact>(), quickContactMatches("00", listOf(bob, carol)))
        // Typing a longer international form must not match bob whose national
        // digits are a suffix substring of it.
        val alice = DeviceContact(id = "contact_alice", name = "Alice", number = "12025550101")
        assertEquals(listOf(alice), quickContactMatches("+12025550101", listOf(alice, bob)))
    }

    @Test
    fun quickContactMatches_hyphenatedQuery_returnsEmptyViaDialpadOnlySearchDigits() {
        // DeviceContact.searchDigits(dialpadOnly = true) rejects any
        // character other than digits and '+', '*', '#', hyphen included,
        // so a formatted query can never produce quick matches.
        assertEquals(emptyList<DeviceContact>(), quickContactMatches("202-555", listOf(bob, carol)))
    }

    @Test
    fun dialDisplayName_picksFirstContactWhoseNumberEqualsTrimmedNumber() {
        assertEquals("Bob", dialDisplayName(bob.number, listOf(carol, bob)))
        assertEquals("Carol", dialDisplayName(carol.number, listOf(carol, bob)))
    }

    @Test
    fun dialDisplayName_fallsBackToTrimmedNumberWhenNoExactNumberMatch() {
        assertEquals("999999", dialDisplayName("999999", listOf(bob, carol)))
        assertEquals(bob.number, dialDisplayName(bob.number, emptyList()))
    }

    @Test
    fun decideSingleCall_usesQuickMatchContactNameAsDisplayName() {
        val input = inputFor(
            rawNumber = bob.number,
            lines = twoSimTwoSipLines,
            selectedLineId = sim1Id,
            quickMatches = listOf(bob)
        )
        assertEquals(
            DialAction.PlaceCall(number = bob.number, lineId = sim1Id, displayName = "Bob", withVideo = false),
            decideSingleCall(input)
        )
    }

    // =========================================================================
    // 14. Single-button state
    // =========================================================================

    @Test
    fun singleButtonState_blankNumber_canPlaceFalseDespiteValidSim() {
        assertEquals(
            DialpadSingleButtonState(
                flavor = DialpadSingleButtonFlavor.SIM_LINE,
                actionKind = DialpadSingleButtonActionKind.PLACE_CALL,
                canPlace = false,
                askOnDial = false,
                sipNeedsLine = false,
                showSipAudioVideoButtons = false
            ),
            singleStateFor("   ", twoSimTwoSipLines, sim1Id)
        )
    }

    @Test
    fun singleButtonState_sipNeedsLine_canPlaceFalseDespiteValidSim() {
        assertEquals(
            DialpadSingleButtonState(
                flavor = DialpadSingleButtonFlavor.SIP_NEEDS_LINE,
                actionKind = DialpadSingleButtonActionKind.OPEN_SIP_LINE_MENU,
                canPlace = false,
                askOnDial = false,
                sipNeedsLine = true,
                showSipAudioVideoButtons = false
            ),
            singleStateFor("alice@acme.com", twoSimTwoSipLines, sim1Id)
        )
    }

    @Test
    fun singleButtonState_emergencyForcedNoValidLine_canPlaceTrueEmergencyFlavor() {
        assertEquals(
            DialpadSingleButtonState(
                flavor = DialpadSingleButtonFlavor.EMERGENCY,
                actionKind = DialpadSingleButtonActionKind.PLACE_CALL,
                canPlace = true,
                askOnDial = false,
                sipNeedsLine = false,
                showSipAudioVideoButtons = false
            ),
            singleStateFor("112", oneSimOneSipLines, selectedLineId = null, forceEmergencyViaSim = true)
        )
    }

    @Test
    fun singleButtonState_noValidLinePlain_isNoLineOpenLineMenuCannotPlace() {
        assertEquals(
            DialpadSingleButtonState(
                flavor = DialpadSingleButtonFlavor.NO_LINE,
                actionKind = DialpadSingleButtonActionKind.OPEN_LINE_MENU,
                canPlace = false,
                askOnDial = false,
                sipNeedsLine = false,
                showSipAudioVideoButtons = false
            ),
            singleStateFor("200", oneSimOneSipLines, selectedLineId = null)
        )
    }

    @Test
    fun singleButtonState_noValidLineSipLike_isNoLineOpenSipLineMenuCannotPlace() {
        // Lead integration alignment: the no-valid-line + SIP-like branch reports
        // OPEN_SIP_LINE_MENU, matching decideSingleCall's OpenLineMenu(sipOnly = true).
        assertEquals(
            DialpadSingleButtonState(
                flavor = DialpadSingleButtonFlavor.NO_LINE,
                actionKind = DialpadSingleButtonActionKind.OPEN_SIP_LINE_MENU,
                canPlace = false,
                askOnDial = false,
                sipNeedsLine = false,
                showSipAudioVideoButtons = false
            ),
            singleStateFor("alice@acme.com", oneSimTwoSipLines, selectedLineId = null)
        )
        val input = inputFor("alice@acme.com", oneSimTwoSipLines, selectedLineId = null)
        assertEquals(DialAction.OpenLineMenu(sipOnly = true), decideSingleCall(input))
    }

    @Test
    fun singleButtonState_alwaysAskNotPicked_isAskLineAndCanPlace() {
        assertEquals(
            DialpadSingleButtonState(
                flavor = DialpadSingleButtonFlavor.ASK_LINE,
                actionKind = DialpadSingleButtonActionKind.ASK_LINE,
                canPlace = true,
                askOnDial = true,
                sipNeedsLine = false,
                showSipAudioVideoButtons = false
            ),
            singleStateFor(
                rawNumber = "200",
                lines = twoSimTwoSipLines,
                selectedLineId = sim1Id,
                listTapBehavior = ListTapBehavior.ALWAYS_ASK,
                sessionPickedLine = false
            )
        )
    }

    @Test
    fun singleButtonState_selectedSimSmart_isSimLinePlaceCall() {
        assertEquals(
            DialpadSingleButtonState(
                flavor = DialpadSingleButtonFlavor.SIM_LINE,
                actionKind = DialpadSingleButtonActionKind.PLACE_CALL,
                canPlace = true,
                askOnDial = false,
                sipNeedsLine = false,
                showSipAudioVideoButtons = false
            ),
            singleStateFor("200", twoSimTwoSipLines, sim1Id)
        )
    }
}
