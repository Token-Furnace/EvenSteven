package org.evensteven.phone.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SipLineDescriptor
import org.evensteven.phone.model.SimServiceState

class CallRouterTest {

    private val sim1Id = CallLineId.Sim("com.android.phone", "com.android.phone.TelephonyConnectionService", "sim_sub_1", 0)
    private val sim2Id = CallLineId.Sim("com.android.phone", "com.android.phone.TelephonyConnectionService", "sim_sub_2", 0)
    private val sip1Id = CallLineId.Sip("sip_pbx_1")
    private val sip2Id = CallLineId.Sip("sip_zadarma_2")

    private val sim1 = SimLineDescriptor(sim1Id, 0, "Carrier A", customName = "Personal", phoneNumber = "+12025550101")
    private val sim2 = SimLineDescriptor(sim2Id, 1, "Carrier B", customName = "Work", phoneNumber = "+12025550102")

    private val sip1Online = SipLineDescriptor(
        accountId = sip1Id.accountId,
        displayName = "Local PBX",
        username = "101",
        domain = "192.168.1.10",
        enabled = true,
        registrationState = RegistrationState.REGISTERED,
        registrationDetail = "OK"
    )
    private val sip2Offline = SipLineDescriptor(
        accountId = sip2Id.accountId,
        displayName = "Zadarma",
        username = "202",
        domain = "sip.zadarma.com",
        enabled = true,
        registrationState = RegistrationState.ERROR,
        registrationDetail = "SIP 403 Forbidden"
    )

    private val fullLines = AvailableLinesSnapshot(
        sims = listOf(sim1, sim2),
        sips = listOf(sip1Online, sip2Offline)
    )

    private val emergencyDetector = EmergencyNumberDetector { num ->
        num in setOf("112", "911", "101", "102", "103", "104")
    }

    @Test fun duplicateSimRejectsOrdinaryCallsButPreservesEmergencyPreference() {
        val single = AvailableLinesSnapshot(listOf(sim1), emptyList())
        assertEquals(sim1Id, CallRouter.validateSelectedLine(null, single, false))
        val duplicate = single.copy(sims = listOf(sim1, sim1.copy(slotIndex = 1)))
        val ordinary = CallRouter.route("12345", sim1Id, duplicate, RoutingPolicy(), emergencyDetector)
        assertEquals(RouteResult.Rejected(RouteError.SimUnavailable(sim1Id.handleId)), ordinary)
        val emergency = CallRouter.route("911", sim1Id, duplicate, RoutingPolicy(), emergencyDetector)
        assertEquals(RouteResult.Proceed(RouteDecision.PlaceCellularCall(sim1, "911", true)), emergency)
    }

    @Test fun ambiguousPbxExtensionAndStaleFavoriteNeverFallBack() {
        val lines = AvailableLinesSnapshot(
            listOf(sim1), listOf(sip1Online, sip1Online.copy(domain = "other.invalid"))
        )
        val policy = RoutingPolicy(forceEmergencyViaSim = false)
        val extension = CallRouter.route("112", sip1Id, lines, policy, emergencyDetector)
        assertEquals(RouteResult.Rejected(RouteError.SipAccountNotFound(sip1Id.accountId)), extension)
        for (pin in listOf(sip1Id, sim2Id)) {
            val favorite = TapSource.Favorite("12345", "Test", pin)
            assertEquals(
                ListTapDecision.AskUser,
                CallRouter.resolveListTap(favorite, sim1Id, lines, policy, emergencyDetector)
            )
        }
    }

    // =========================================================================
    // 1. EMERGENCY ROUTING (STRICT TOGGLE ON vs OFF)
    // =========================================================================

    @Test
    fun emergencyOn_sipSelected_forcesCellularAndNeverUsesSip() {
        val result = CallRouter.route(
            rawNumber = "112",
            requestedLine = sip1Id,
            lines = fullLines,
            policy = RoutingPolicy(forceEmergencyViaSim = true),
            emergencyDetector = emergencyDetector
        )
        assertTrue(result is RouteResult.Proceed)
        val decision = (result as RouteResult.Proceed).decision
        assertTrue(decision is RouteDecision.PlaceEmergencyCellular)
        assertEquals("112", (decision as RouteDecision.PlaceEmergencyCellular).number)
        assertEquals(sim1, decision.preferredSim)
    }

    @Test
    fun emergencyOn_formattedEmergencyNumber_forcesCellular() {
        val result = CallRouter.route(
            rawNumber = " 9-1-1 ",
            requestedLine = sip1Id,
            lines = fullLines,
            policy = RoutingPolicy(forceEmergencyViaSim = true),
            emergencyDetector = emergencyDetector
        )
        val decision = (result as RouteResult.Proceed).decision
        assertTrue(decision is RouteDecision.PlaceEmergencyCellular)
        assertEquals("911", (decision as RouteDecision.PlaceEmergencyCellular).number)
    }

    @Test
    fun emergencyOn_sim2Selected_usesExactSim2WithEmergencyFlag() {
        val result = CallRouter.route(
            rawNumber = "112",
            requestedLine = sim2Id,
            lines = fullLines,
            policy = RoutingPolicy(forceEmergencyViaSim = true),
            emergencyDetector = emergencyDetector
        )
        val decision = (result as RouteResult.Proceed).decision
        assertTrue(decision is RouteDecision.PlaceCellularCall)
        val cell = decision as RouteDecision.PlaceCellularCall
        assertEquals(sim2, cell.sim)
        assertTrue(cell.isEmergency)
    }

    @Test
    fun emergencyOn_zeroSimsAndSipSelected_stillPlacesEmergencyCellular() {
        val noSimLines = AvailableLinesSnapshot(sims = emptyList(), sips = listOf(sip1Online))
        val result = CallRouter.route(
            rawNumber = "112",
            requestedLine = sip1Id,
            lines = noSimLines,
            policy = RoutingPolicy(forceEmergencyViaSim = true),
            emergencyDetector = emergencyDetector
        )
        val decision = (result as RouteResult.Proceed).decision as RouteDecision.PlaceEmergencyCellular
        assertNull(decision.preferredSim)
        assertEquals("112", decision.number)
    }

    @Test
    fun emergencyOff_localPbxMode_onlineSipSelected_dialsSipWithTelecomBypass() {
        val result = CallRouter.route(
            rawNumber = "112",
            requestedLine = sip1Id,
            lines = fullLines,
            policy = RoutingPolicy(forceEmergencyViaSim = false),
            emergencyDetector = emergencyDetector
        )
        assertTrue(result is RouteResult.Proceed)
        val sipDecision = (result as RouteResult.Proceed).decision as RouteDecision.PlaceSipCall
        assertEquals(sip1Id.accountId, sipDecision.accountId)
        assertEquals("sip:112@192.168.1.10", sipDecision.target)
        assertTrue("MUST bypass Telecom so Android cannot hijack 112 to cellular!", sipDecision.bypassTelecomForEmergency)
    }

    @Test
    fun emergencyOff_localPbxMode_offlineSipSelected_BLOCKS_andNeverFallsBackToSim() {
        val result = CallRouter.route(
            rawNumber = "911",
            requestedLine = sip2Id,
            lines = fullLines,
            policy = RoutingPolicy(forceEmergencyViaSim = false),
            emergencyDetector = emergencyDetector
        )
        assertTrue(result is RouteResult.Rejected)
        val err = (result as RouteResult.Rejected).error
        assertTrue(err is RouteError.SipAccountNotOnline)
    }

    @Test
    fun emergencyOff_localPbxMode_noLineSelected_BLOCKS() {
        val result = CallRouter.route(
            rawNumber = "112",
            requestedLine = null,
            lines = fullLines,
            policy = RoutingPolicy(forceEmergencyViaSim = false),
            emergencyDetector = emergencyDetector
        )
        assertEquals(RouteResult.Rejected(RouteError.NoLineSelected), result)
    }

    // =========================================================================
    // 2. STRICT FAIL-CLOSED ISOLATION (ZERO FALLBACK BETWEEN SIM & SIP)
    // =========================================================================

    @Test
    fun simRemoved_neverFallsBackToOtherSimOrSip() {
        val onlySim2AndSip = AvailableLinesSnapshot(
            sims = listOf(sim2),
            sips = listOf(sip1Online)
        )
        val result = CallRouter.route(
            rawNumber = "+12025550103",
            requestedLine = sim1Id,
            lines = onlySim2AndSip,
            policy = RoutingPolicy(),
            emergencyDetector = emergencyDetector
        )
        assertTrue(result is RouteResult.Rejected)
        assertTrue((result as RouteResult.Rejected).error is RouteError.SimUnavailable)
    }

    @Test
    fun selectedSimRemovedBeforePlacement_rejectsUnavailable_placesNothing_andLeavesOtherLinesUntouched() {
        // Issue #27: the selected line disappears between selection and placement.
        val remaining = AvailableLinesSnapshot(sims = listOf(sim2), sips = listOf(sip1Online))
        val ordinary = CallRouter.route("12345", sim1Id, remaining, RoutingPolicy(), emergencyDetector)
        assertEquals(RouteResult.Rejected(RouteError.SimUnavailable(sim1Id.handleId)), ordinary)
        assertTrue("vanished line must produce no placement decision", ordinary !is RouteResult.Proceed)

        // Other lines untouched: each still routes exactly to itself.
        assertEquals(
            RouteResult.Proceed(RouteDecision.PlaceCellularCall(sim2, "12345", false)),
            CallRouter.route("12345", sim2Id, remaining, RoutingPolicy(), emergencyDetector)
        )
        assertEquals(
            RouteResult.Proceed(RouteDecision.PlaceSipCall(sip1Id.accountId, "Local PBX", "sip:12345@192.168.1.10", false)),
            CallRouter.route("12345", sip1Id, remaining, RoutingPolicy(), emergencyDetector)
        )

        // Emergency path preserved: force-on emergency still proceeds via the first SIM.
        assertEquals(
            RouteResult.Proceed(RouteDecision.PlaceEmergencyCellular(sim2, "911")),
            CallRouter.route("911", sim1Id, remaining, RoutingPolicy(), emergencyDetector)
        )
    }

    @Test
    fun selectedSipRemovedBeforePlacement_rejectsNotFound_placesNothing_andEmergencyStillProceeds() {
        val remaining = AvailableLinesSnapshot(sims = listOf(sim1), sips = listOf(sip2Offline))
        val ordinary = CallRouter.route("200", sip1Id, remaining, RoutingPolicy(), emergencyDetector)
        assertEquals(RouteResult.Rejected(RouteError.SipAccountNotFound(sip1Id.accountId)), ordinary)
        assertTrue("vanished SIP must produce no placement decision", ordinary !is RouteResult.Proceed)

        // Force-on emergency keeps the cellular path even though the selected SIP vanished.
        assertEquals(
            RouteResult.Proceed(RouteDecision.PlaceEmergencyCellular(sim1, "112")),
            CallRouter.route("112", sip1Id, remaining, RoutingPolicy(), emergencyDetector)
        )
        // Local-PBX mode (force-off) emergency on a vanished SIP blocks; it never falls back to SIM.
        assertEquals(
            RouteResult.Rejected(RouteError.SipAccountNotFound(sip1Id.accountId)),
            CallRouter.route(
                "112", sip1Id, remaining, RoutingPolicy(forceEmergencyViaSim = false), emergencyDetector
            )
        )
    }

    @Test
    fun validateSelectedLine_whenSipRemoved_resetsToNullInsteadOfSwitchingToRemainingLines() {
        val lines = AvailableLinesSnapshot(sims = listOf(sim1), sips = listOf(sip2Offline))
        assertNull(CallRouter.validateSelectedLine(sip1Id, lines, hasEverSelectedLine = true))
        // An intact line still validates unchanged.
        assertEquals(sim1Id, CallRouter.validateSelectedLine(sim1Id, lines, hasEverSelectedLine = true))
    }

    @Test
    fun twoActiveSims_selectedRemoved_resetsToNull_andOtherSimStillRoutes() {
        val remaining = AvailableLinesSnapshot(sims = listOf(sim2), sips = emptyList())
        assertNull(CallRouter.validateSelectedLine(sim1Id, remaining, hasEverSelectedLine = true))
        assertEquals(sim2Id, CallRouter.validateSelectedLine(sim2Id, remaining, hasEverSelectedLine = true))
    }

    @Test
    fun sipOffline_neverFallsBackToSimOrOtherOnlineSip() {
        val result = CallRouter.route(
            rawNumber = "105",
            requestedLine = sip2Id,
            lines = fullLines,
            policy = RoutingPolicy(),
            emergencyDetector = emergencyDetector
        )
        assertTrue(result is RouteResult.Rejected)
        val err = (result as RouteResult.Rejected).error as RouteError.SipAccountNotOnline
        assertEquals("Zadarma", err.accountLabel)
        assertEquals(RegistrationState.ERROR, err.state)
    }

    @Test
    fun sipDisabled_neverFallsBackToSim() {
        val disabledSip = sip1Online.copy(enabled = false)
        val lines = AvailableLinesSnapshot(sims = listOf(sim1), sips = listOf(disabledSip))
        val result = CallRouter.route(
            rawNumber = "105",
            requestedLine = sip1Id,
            lines = lines,
            policy = RoutingPolicy(),
            emergencyDetector = emergencyDetector
        )
        assertTrue(result is RouteResult.Rejected)
        assertTrue((result as RouteResult.Rejected).error is RouteError.SipAccountDisabled)
    }

    @Test
    fun sipDeleted_neverFallsBackToSim() {
        val result = CallRouter.route(
            rawNumber = "105",
            requestedLine = CallLineId.Sip("deleted_account"),
            lines = fullLines,
            policy = RoutingPolicy(),
            emergencyDetector = emergencyDetector
        )
        assertTrue(result is RouteResult.Rejected)
        assertTrue((result as RouteResult.Rejected).error is RouteError.SipAccountNotFound)
    }

    @Test
    fun sipUriOnSimLine_isStrictlyRejected() {
        val result = CallRouter.route(
            rawNumber = "alice@pbx.local",
            requestedLine = sim1Id,
            lines = fullLines,
            policy = RoutingPolicy(),
            emergencyDetector = emergencyDetector
        )
        assertTrue(result is RouteResult.Rejected)
        assertTrue((result as RouteResult.Rejected).error is RouteError.InvalidNumberForSim)
    }

    @Test
    fun ussdCodeOnSim_isNotTreatedAsEmergencyAndPreservesSymbols() {
        val result = CallRouter.route(
            rawNumber = "*101#",
            requestedLine = sim1Id,
            lines = fullLines,
            policy = RoutingPolicy(forceEmergencyViaSim = true),
            emergencyDetector = emergencyDetector
        )
        val cell = (result as RouteResult.Proceed).decision as RouteDecision.PlaceCellularCall
        assertEquals(sim1, cell.sim)
        assertEquals("*101#", cell.number)
        assertFalse(cell.isEmergency)
    }

    @Test
    fun normalSipCall_doesNotBypassTelecom() {
        val result = CallRouter.route(
            rawNumber = "200",
            requestedLine = sip1Id,
            lines = fullLines,
            policy = RoutingPolicy(forceEmergencyViaSim = false),
            emergencyDetector = emergencyDetector
        )
        val sip = (result as RouteResult.Proceed).decision as RouteDecision.PlaceSipCall
        assertEquals(sip1Id.accountId, sip.accountId)
        assertEquals("sip:200@192.168.1.10", sip.target)
        assertFalse(sip.bypassTelecomForEmergency)
    }

    @Test
    fun sipLine_bareName_expandsToAccountDomain() {
        val result = CallRouter.route(
            rawNumber = "doug",
            requestedLine = sip1Id,
            lines = fullLines,
            policy = RoutingPolicy(),
            emergencyDetector = emergencyDetector
        )
        val sip = (result as RouteResult.Proceed).decision as RouteDecision.PlaceSipCall
        assertEquals("sip:doug@192.168.1.10", sip.target)
    }

    @Test
    fun sipLine_remoteDomainUri_isPreserved() {
        val result = CallRouter.route(
            rawNumber = "alice@acme.com",
            requestedLine = sip1Id,
            lines = fullLines,
            policy = RoutingPolicy(),
            emergencyDetector = emergencyDetector
        )
        val sip = (result as RouteResult.Proceed).decision as RouteDecision.PlaceSipCall
        assertEquals("sip:alice@acme.com", sip.target)
    }

    @Test
    fun sipLine_sipsUri_isPreserved() {
        val result = CallRouter.route(
            rawNumber = "sips:alice@acme.com",
            requestedLine = sip1Id,
            lines = fullLines,
            policy = RoutingPolicy(),
            emergencyDetector = emergencyDetector
        )
        val sip = (result as RouteResult.Proceed).decision as RouteDecision.PlaceSipCall
        assertEquals("sips:alice@acme.com", sip.target)
    }

    @Test
    fun sipLine_invalidUri_isRejected() {
        val result = CallRouter.route(
            rawNumber = "alice@acme.com extra",
            requestedLine = sip1Id,
            lines = fullLines,
            policy = RoutingPolicy(),
            emergencyDetector = emergencyDetector
        )
        assertTrue(result is RouteResult.Rejected)
        assertTrue((result as RouteResult.Rejected).error is RouteError.InvalidSipTarget)
    }

    @Test
    fun sipLine_featureCode_isKeptAsLegacyDialString() {
        val result = CallRouter.route(
            rawNumber = "*101#",
            requestedLine = sip1Id,
            lines = fullLines,
            policy = RoutingPolicy(),
            emergencyDetector = emergencyDetector
        )
        val sip = (result as RouteResult.Proceed).decision as RouteDecision.PlaceSipCall
        assertEquals("sip:*101#@192.168.1.10", sip.target)
    }

    @Test
    fun simLine_bareLetters_areRejectedInsteadOfDialingEmptyNumber() {
        val result = CallRouter.route(
            rawNumber = "doug",
            requestedLine = sim1Id,
            lines = fullLines,
            policy = RoutingPolicy(),
            emergencyDetector = emergencyDetector
        )
        assertTrue(result is RouteResult.Rejected)
        assertTrue((result as RouteResult.Rejected).error is RouteError.InvalidNumberForSim)
    }

    @Test
    fun simLine_vanityNumber_isRejectedInsteadOfSilentlyTruncated() {
        val result = CallRouter.route(
            rawNumber = "1-800-FLOWERS",
            requestedLine = sim1Id,
            lines = fullLines,
            policy = RoutingPolicy(),
            emergencyDetector = emergencyDetector
        )
        assertTrue(result is RouteResult.Rejected)
        assertTrue((result as RouteResult.Rejected).error is RouteError.InvalidNumberForSim)
    }

    @Test
    fun emptyOrBlankNumber_isRejected() {
        val res = CallRouter.route(
            rawNumber = "   ",
            requestedLine = sim1Id,
            lines = fullLines,
            policy = RoutingPolicy(),
            emergencyDetector = emergencyDetector
        )
        assertEquals(RouteResult.Rejected(RouteError.EmptyNumber), res)
    }

    // =========================================================================
    // 3. SELECTION VALIDATION (NO SILENT LINE JUMPING)
    // =========================================================================

    @Test
    fun validateSelectedLine_whenSipDisabled_resetsToNullInsteadOfSwitchingToSim() {
        val lines = AvailableLinesSnapshot(
            sims = listOf(sim1),
            sips = listOf(sip1Online.copy(enabled = false))
        )
        val validated = CallRouter.validateSelectedLine(
            current = sip1Id,
            lines = lines,
            hasEverSelectedLine = true
        )
        assertNull(validated)
    }

    @Test
    fun validateSelectedLine_whenSim1Removed_resetsToNullInsteadOfSwitchingToSim2() {
        val lines = AvailableLinesSnapshot(sims = listOf(sim2), sips = emptyList())
        val validated = CallRouter.validateSelectedLine(
            current = sim1Id,
            lines = lines,
            hasEverSelectedLine = true
        )
        assertNull(validated)
    }

    @Test
    fun validateSelectedLine_firstRunWithMultipleLines_staysNullForExplicitChoice() {
        val validated = CallRouter.validateSelectedLine(
            current = null,
            lines = fullLines,
            hasEverSelectedLine = false
        )
        assertNull(validated)
    }

    @Test
    fun validateSelectedLine_firstRunWithSingleLine_autoSelectsOnlyLine() {
        val singleSim = AvailableLinesSnapshot(sims = listOf(sim1), sips = emptyList())
        val validated = CallRouter.validateSelectedLine(
            current = null,
            lines = singleSim,
            hasEverSelectedLine = false
        )
        assertEquals(sim1Id, validated)
    }

    @Test
    fun validateSelectedLine_afterPreviousSelectionVanished_staysNullEvenIfOneLineLeft() {
        val singleSim = AvailableLinesSnapshot(sims = listOf(sim1), sips = emptyList())
        val validated = CallRouter.validateSelectedLine(
            current = null,
            lines = singleSim,
            hasEverSelectedLine = true
        )
        assertNull(validated)
    }

    // =========================================================================
    // 4. LIST TAP BEHAVIOR (SMART / ALWAYS_SELECTED / ALWAYS_ASK)
    // =========================================================================

    @Test
    fun listTap_alwaysAsk_asksForRecentUnpinnedFavoriteAndContact_butHonorsPinnedFavorite() {
        val policy = RoutingPolicy(forceEmergencyViaSim = true, listTapBehavior = ListTapBehavior.ALWAYS_ASK)
        assertEquals(
            ListTapDecision.AskUser,
            CallRouter.resolveListTap(TapSource.Recent("+12025550104", "A", sim1Id), sim1Id, fullLines, policy, emergencyDetector)
        )
        assertEquals(
            ListTapDecision.AskUser,
            CallRouter.resolveListTap(TapSource.Favorite("205", "PBX", null), sip1Id, fullLines, policy, emergencyDetector)
        )
        // Explicitly pinned favorite line MUST dial directly even under ALWAYS_ASK
        assertEquals(
            ListTapDecision.DialWithLine(sip1Id),
            CallRouter.resolveListTap(TapSource.Favorite("205", "PBX", sip1Id), sim1Id, fullLines, policy, emergencyDetector)
        )
        // If that pinned favorite line was deleted/disabled, fail closed to AskUser (never fall back)
        assertEquals(
            ListTapDecision.AskUser,
            CallRouter.resolveListTap(
                TapSource.Favorite("205", "PBX", CallLineId.Sip("deleted_sip")),
                sim1Id,
                fullLines,
                policy,
                emergencyDetector
            )
        )
        assertEquals(
            ListTapDecision.AskUser,
            CallRouter.resolveListTap(TapSource.Contact("+12025550104", "B"), sim1Id, fullLines, policy, emergencyDetector)
        )
    }

    @Test
    fun listTap_alwaysAsk_emergencyWithForceOn_forcesCellular_andWithForceOff_honorsPinnedOrAsks() {
        val forceOn = RoutingPolicy(forceEmergencyViaSim = true, listTapBehavior = ListTapBehavior.ALWAYS_ASK)
        assertEquals(
            ListTapDecision.DialWithLine(null),
            CallRouter.resolveListTap(TapSource.Favorite("101", "Fire/PBX", sip1Id), sip1Id, fullLines, forceOn, emergencyDetector)
        )

        val forceOff = RoutingPolicy(forceEmergencyViaSim = false, listTapBehavior = ListTapBehavior.ALWAYS_ASK)
        assertEquals(
            ListTapDecision.DialWithLine(sip1Id),
            CallRouter.resolveListTap(TapSource.Favorite("101", "PBX 101", sip1Id), sip1Id, fullLines, forceOff, emergencyDetector)
        )
        assertEquals(
            ListTapDecision.AskUser,
            CallRouter.resolveListTap(TapSource.Favorite("101", "PBX 101", null), sip1Id, fullLines, forceOff, emergencyDetector)
        )
    }

    @Test
    fun listTap_smartRemember_recentWithDeletedSip_asksUserInsteadOfUsingSim() {
        val policy = RoutingPolicy(forceEmergencyViaSim = true, listTapBehavior = ListTapBehavior.SMART_REMEMBER)
        val decision = CallRouter.resolveListTap(
            source = TapSource.Recent("305", "Office", CallLineId.Sip("deleted_sip")),
            currentSelectedLine = sim1Id,
            lines = fullLines,
            policy = policy,
            emergencyDetector = emergencyDetector
        )
        assertEquals(ListTapDecision.AskUser, decision)
    }

    @Test
    fun listTap_smartRemember_recentWithValidSip_dialsSameSipEvenIfSimSelected() {
        val policy = RoutingPolicy(forceEmergencyViaSim = true, listTapBehavior = ListTapBehavior.SMART_REMEMBER)
        val decision = CallRouter.resolveListTap(
            source = TapSource.Recent("305", "Office", sip1Id),
            currentSelectedLine = sim1Id,
            lines = fullLines,
            policy = policy,
            emergencyDetector = emergencyDetector
        )
        assertEquals(ListTapDecision.DialWithLine(sip1Id), decision)
    }

    @Test
    fun listTap_alwaysSelectedLine_usesSelectedLineOverRecentLine() {
        val policy = RoutingPolicy(forceEmergencyViaSim = true, listTapBehavior = ListTapBehavior.ALWAYS_SELECTED_LINE)
        val decision = CallRouter.resolveListTap(
            source = TapSource.Recent("305", "Office", sip1Id),
            currentSelectedLine = sim2Id,
            lines = fullLines,
            policy = policy,
            emergencyDetector = emergencyDetector
        )
        assertEquals(ListTapDecision.DialWithLine(sim2Id), decision)
    }

    // =========================================================================
    // 5. CallLineId SERIALIZATION ROBUSTNESS
    // =========================================================================

    @Test
    fun callLineId_storageKeyRoundTripAndMalformedRejection() {
        assertEquals(sim1Id, CallLineId.fromStorageKey(sim1Id.storageKey))
        assertEquals(sip1Id, CallLineId.fromStorageKey(sip1Id.storageKey))

        val simWithPipeInId = CallLineId.Sim("com.test", "com.test.Svc", "id|with|pipe", 0)
        assertEquals(simWithPipeInId, CallLineId.fromStorageKey(simWithPipeInId.storageKey))

        assertNull(CallLineId.fromStorageKey(null))
        assertNull(CallLineId.fromStorageKey(""))
        assertNull(CallLineId.fromStorageKey("sim:"))
        assertNull(CallLineId.fromStorageKey("sim:|id"))
        assertNull(CallLineId.fromStorageKey("sim:comp|"))
        assertNull(CallLineId.fromStorageKey("sip:"))
        assertNull(CallLineId.fromStorageKey("unknown:123"))
    }

    // =========================================================================
    // 6. EMERGENCY NO-SIM ROUTING (emergencyNoSimLine policy)
    // =========================================================================

    private val noSimLines = AvailableLinesSnapshot(
        sims = emptyList(),
        sips = listOf(sip1Online, sip2Offline)
    )

    @Test
    fun emergencyNoSimLine_noSims_pickedSipRegistered_sendsToSip() {
        // No SIMs + picked SIP registered -> SipCall with bypassTelecomForEmergency=true
        val result = CallRouter.route(
            rawNumber = "911",
            requestedLine = null,
            lines = noSimLines,
            policy = RoutingPolicy(forceEmergencyViaSim = false, emergencyNoSimLine = sip1Id),
            emergencyDetector = emergencyDetector
        )
        assertTrue(result is RouteResult.Proceed)
        val decision = (result as RouteResult.Proceed).decision as RouteDecision.PlaceSipCall
        assertEquals(sip1Id.accountId, decision.accountId)
        assertEquals("sip:911@192.168.1.10", decision.target)
        assertTrue(decision.bypassTelecomForEmergency)
    }

    @Test
    fun emergencyNoSimLine_allSimsOutOfService_pickedSipOnline_sendsToSip() {
        // All SIMs OUT_OF_SERVICE + picked SIP -> SipCall
        val lines = AvailableLinesSnapshot(
            sims = listOf(
                SimLineDescriptor(sim1Id, 0, "Carrier A", serviceState = SimServiceState.OUT_OF_SERVICE),
                SimLineDescriptor(sim2Id, 1, "Carrier B", serviceState = SimServiceState.OUT_OF_SERVICE)
            ),
            sips = listOf(sip1Online)
        )
        val result = CallRouter.route(
            rawNumber = "112",
            requestedLine = null,
            lines = lines,
            policy = RoutingPolicy(forceEmergencyViaSim = false, emergencyNoSimLine = sip1Id),
            emergencyDetector = emergencyDetector
        )
        assertTrue(result is RouteResult.Proceed)
        val decision = (result as RouteResult.Proceed).decision as RouteDecision.PlaceSipCall
        assertEquals(sip1Id.accountId, decision.accountId)
    }

    @Test
    fun emergencyNoSimLine_oneUnknownSim_pickedSip_forceOn_stillUsesSim() {
        // One UNKNOWN SIM + picked SIP + force on -> NOT sip (EmergencyCellular/Cellular per Rule1)
        val lines = AvailableLinesSnapshot(
            sims = listOf(
                SimLineDescriptor(sim1Id, 0, "Carrier A", serviceState = SimServiceState.UNKNOWN)
            ),
            sips = listOf(sip1Online)
        )
        val result = CallRouter.route(
            rawNumber = "911",
            requestedLine = null,
            lines = lines,
            policy = RoutingPolicy(forceEmergencyViaSim = true, emergencyNoSimLine = sip1Id),
            emergencyDetector = emergencyDetector
        )
        assertTrue(result is RouteResult.Proceed)
        val decision = (result as RouteResult.Proceed).decision
        // Force on takes precedence over emergencyNoSimLine because rule 1 comes after rule 0
        assertTrue(decision is RouteDecision.PlaceCellularCall || decision is RouteDecision.PlaceEmergencyCellular)
    }

    @Test
    fun emergencyNoSimLine_pickedSipOffline_rejectedSipAccountNotOnline() {
        // Picked SIP offline (UNREGISTERED) -> Rejected SipAccountNotOnline
        val lines = AvailableLinesSnapshot(
            sims = emptyList(),
            sips = listOf(sip2Offline) // sip2 is ERROR state
        )
        val result = CallRouter.route(
            rawNumber = "112",
            requestedLine = null,
            lines = lines,
            policy = RoutingPolicy(forceEmergencyViaSim = false, emergencyNoSimLine = sip2Id),
            emergencyDetector = emergencyDetector
        )
        assertTrue(result is RouteResult.Rejected)
        val err = (result as RouteResult.Rejected).error as RouteError.SipAccountNotOnline
        assertEquals("Zadarma", err.accountLabel)
    }

    @Test
    fun emergencyNoSimLine_pickedSipMissing_rejectedSipAccountNotFound() {
        // Picked SIP missing -> Rejected SipAccountNotFound
        val lines = AvailableLinesSnapshot(
            sims = emptyList(),
            sips = emptyList()
        )
        val result = CallRouter.route(
            rawNumber = "911",
            requestedLine = null,
            lines = lines,
            policy = RoutingPolicy(forceEmergencyViaSim = false, emergencyNoSimLine = CallLineId.Sip("missing_account")),
            emergencyDetector = emergencyDetector
        )
        assertTrue(result is RouteResult.Rejected)
        assertTrue((result as RouteResult.Rejected).error is RouteError.SipAccountNotFound)
    }

    @Test
    fun emergencyNoSimLine_noPicked_noSims_emergencyCellularPreferredSimNull() {
        // No picked + no SIMs -> EmergencyCellular(preferredSim=null) unchanged
        val result = CallRouter.route(
            rawNumber = "911",
            requestedLine = null,
            lines = noSimLines,
            policy = RoutingPolicy(forceEmergencyViaSim = true, emergencyNoSimLine = null),
            emergencyDetector = emergencyDetector
        )
        assertTrue(result is RouteResult.Proceed)
        val decision = (result as RouteResult.Proceed).decision as RouteDecision.PlaceEmergencyCellular
        assertNull(decision.preferredSim)
        assertEquals("911", decision.number)
    }

    @Test
    fun emergencyNoSimLine_forceOff_noCellular_pickedSip_sendsToSip() {
        // Force off + no cellular + picked SIP -> SipCall
        val lines = AvailableLinesSnapshot(
            sims = emptyList(),
            sips = listOf(sip1Online)
        )
        val result = CallRouter.route(
            rawNumber = "112",
            requestedLine = null,
            lines = lines,
            policy = RoutingPolicy(forceEmergencyViaSim = false, emergencyNoSimLine = sip1Id),
            emergencyDetector = emergencyDetector
        )
        assertTrue(result is RouteResult.Proceed)
        val decision = (result as RouteResult.Proceed).decision as RouteDecision.PlaceSipCall
        assertEquals(sip1Id.accountId, decision.accountId)
    }

    @Test
    fun emergencyNoSimLine_pickedSimOutOfService_keepsExactEmergencyPreference() {
        val chosen = sim2.copy(serviceState = SimServiceState.OUT_OF_SERVICE)
        val lines = fullLines.copy(sims = listOf(sim1.copy(serviceState = SimServiceState.OUT_OF_SERVICE), chosen))
        val policy = RoutingPolicy(forceEmergencyViaSim = false, emergencyNoSimLine = sim2Id)
        assertEquals(
            RouteResult.Proceed(RouteDecision.PlaceCellularCall(chosen, "112", true)),
            CallRouter.route("1-1-2", sim1Id, lines, policy, emergencyDetector)
        )
    }

    @Test
    fun emergencyRetry_pickedSimAfterSipFailure_doesNotSelectSipAgain() {
        val chosen = sim2.copy(serviceState = SimServiceState.OUT_OF_SERVICE)
        val lines = fullLines.copy(sims = listOf(chosen))
        val policy = RoutingPolicy(forceEmergencyViaSim = true, emergencyNoSimLine = sip2Id)
        val first = CallRouter.route("112", sim1Id, lines, policy, emergencyDetector)
        assertTrue((first as RouteResult.Rejected).error is RouteError.SipAccountNotOnline)
        assertEquals(
            RouteResult.Proceed(RouteDecision.PlaceCellularCall(chosen, "112", true)),
            CallRouter.route("112", sim2Id, lines, policy, emergencyDetector, isEmergencyRetry = true)
        )
    }

    @Test
    fun emergencyRetry_respectsChosenLineWhenNormalServiceReturns() {
        val policy = RoutingPolicy(forceEmergencyViaSim = true, emergencyNoSimLine = sip2Id)
        val retry = CallRouter.route("112", sip1Id, fullLines, policy, emergencyDetector, isEmergencyRetry = true)
        val sip = (retry as RouteResult.Proceed).decision as RouteDecision.PlaceSipCall
        assertEquals(sip1Id.accountId, sip.accountId)
        assertTrue(sip.bypassTelecomForEmergency)
        assertEquals(
            RouteResult.Rejected(RouteError.SimUnavailable(sim2Id.handleId)),
            CallRouter.route("112", sim2Id, fullLines.copy(sims = listOf(sim1)), policy, emergencyDetector, isEmergencyRetry = true)
        )
    }

    @Test
    fun emergencyPickedSim_missingAmbiguousAbsentOrOffNeverSwitchesLines() {
        val other = sim1.copy(serviceState = SimServiceState.OUT_OF_SERVICE)
        val chosen = sim2.copy(serviceState = SimServiceState.OUT_OF_SERVICE)
        for (sims in listOf(
            listOf(other),
            listOf(other, chosen, chosen),
            listOf(other, chosen.copy(serviceState = SimServiceState.SIM_ABSENT)),
            listOf(other, chosen.copy(serviceState = SimServiceState.AIRPLANE_MODE))
        )) {
            val lines = fullLines.copy(sims = sims)
            val policy = RoutingPolicy(emergencyNoSimLine = sim2Id)
            val expected = RouteResult.Rejected(RouteError.SimUnavailable(sim2Id.handleId))
            assertEquals(expected, CallRouter.route("112", sip1Id, lines, policy, emergencyDetector))
            assertEquals(
                expected,
                CallRouter.route("112", sim2Id, lines, policy.copy(emergencyNoSimLine = sip1Id),
                    emergencyDetector, isEmergencyRetry = true)
            )
        }
    }
}
