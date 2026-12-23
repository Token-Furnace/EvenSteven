package org.evensteven.phone.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SipLineDescriptor

/**
 * Behavioral regression coverage for the pure routing extraction.
 *
 * Scope: [RoutingPolicyEngine] / [DialStringNormalizer] regressions (sections A-D and F)
 * plus a small adapter-parity spot check through the existing [CallRouter] public API
 * (section E). No device and no Android dependencies: deterministic JVM tests only.
 *
 * Restricted-SIM audit (section G): grep of main sources found a restricted concept only in
 * `SimRepository.SimStatus.RESTRICTED` (permission-gated inventory: no READ_PHONE_STATE or a
 * SecurityException yields RESTRICTED with empty bindings) and its settings UI string. The
 * router itself has no restricted-SIM state. A SIM absent from the snapshot -- unknown,
 * vanished, or simply not inventoried -- is not found by the router: normal dialing fails
 * closed with SimUnavailable and never falls back, while the preserved emergency force-on
 * policy still routes to EmergencyCellular(first SIM). No new restricted state is invented here.
 */
class CallRouterPureExtractionRegressionTest {

    // Mirrors CallRouterTest's fake detector. Note the bare code "101" is emergency,
    // while the USSD candidate "*101#" is not in the set -- the tests below rely on that.
    private val emergencyNumbers = setOf("112", "911", "101", "102", "103", "104")
    private val isEmergencyNumber: (String) -> Boolean = { it in emergencyNumbers }

    private val sim1 = SimRoutingLine(storageKey = "sim:svc|sim_sub_1", handleId = "sim_sub_1")
    private val sim2 = SimRoutingLine(storageKey = "sim:svc|sim_sub_2", handleId = "sim_sub_2")

    private val sim1Ref = RoutingLineRef.SimRef(storageKey = sim1.storageKey, handleId = sim1.handleId)
    private val sim2Ref = RoutingLineRef.SimRef(storageKey = sim2.storageKey, handleId = sim2.handleId)

    private fun sipLine(
        accountId: String = "sip_pbx_1",
        domain: String = "192.168.1.10",
        enabled: Boolean = true,
        state: RoutingRegistrationState = RoutingRegistrationState.REGISTERED,
        detail: String = "OK",
        label: String = "Local PBX"
    ): SipRoutingLine = SipRoutingLine(
        accountId = accountId,
        domain = domain,
        enabled = enabled,
        registrationState = state,
        registrationDetail = detail,
        effectiveLabel = label
    )

    private val sipOnline = sipLine()

    private val sipRef = RoutingLineRef.SipRef(accountId = sipOnline.accountId)

    private val sipOfflineError = sipLine(
        accountId = "sip_zadarma_2",
        domain = "sip.zadarma.com",
        state = RoutingRegistrationState.ERROR,
        detail = "SIP 403 Forbidden",
        label = "Zadarma"
    )

    private val fullSnapshot = RoutingSnapshot(
        sims = listOf(sim1, sim2),
        sips = listOf(sipOnline, sipOfflineError)
    )

    private val forceOn = RoutingPolicyInput()
    private val forceOff = RoutingPolicyInput(forceEmergencyViaSim = false)

    private fun routePure(
        rawNumber: String,
        requestedLine: RoutingLineRef,
        snapshot: RoutingSnapshot = fullSnapshot,
        policy: RoutingPolicyInput = forceOn
    ): RoutingOutcome = RoutingPolicyEngine.route(
        rawNumber = rawNumber,
        requestedLine = requestedLine,
        lines = snapshot,
        policy = policy,
        isEmergencyNumber = isEmergencyNumber
    )

    // =========================================================================
    // A. Pure engine route matrix
    // =========================================================================

    @Test
    fun emergencyForceOn_sipSelected_routesEmergencyCellularViaFirstSim() {
        assertEquals(
            RoutingOutcome.EmergencyCellular(preferredSim = sim1, number = "112"),
            routePure("112", sipRef)
        )
    }

    @Test
    fun emergencyForceOn_exactSim_routesCellularWithEmergencyFlag() {
        assertEquals(
            RoutingOutcome.Cellular(sim = sim2, number = "112", isEmergency = true),
            routePure("112", sim2Ref)
        )
    }

    @Test
    fun emergencyForceOn_noSims_routesEmergencyCellularWithNullPreferredSim() {
        val noSims = RoutingSnapshot(sims = emptyList(), sips = listOf(sipOnline))
        assertEquals(
            RoutingOutcome.EmergencyCellular(preferredSim = null, number = "112"),
            routePure("112", sipRef, snapshot = noSims)
        )
    }

    @Test
    fun emergencyForceOn_formatted911_normalizesEmergencyCandidate() {
        assertEquals(
            RoutingOutcome.EmergencyCellular(preferredSim = sim1, number = "911"),
            routePure(" 9-1-1 ", sipRef)
        )
    }

    @Test
    fun emergencyForceOff_onlineSip_routesSipCallWithTelecomBypass() {
        assertEquals(
            RoutingOutcome.SipCall(
                accountId = sipOnline.accountId,
                accountLabel = sipOnline.effectiveLabel,
                target = "sip:112@192.168.1.10",
                bypassTelecomForEmergency = true
            ),
            routePure("112", sipRef, policy = forceOff)
        )
    }

    @Test
    fun emergencyForceOff_registeringSip_rejectedNotOnline() {
        val registering = sipLine(state = RoutingRegistrationState.REGISTERING, detail = "Trying")
        assertEquals(
            RoutingOutcome.Rejected(
                RoutingRejection.SipAccountNotOnline(
                    accountLabel = "Local PBX",
                    state = RoutingRegistrationState.REGISTERING,
                    detail = "Trying"
                )
            ),
            routePure("112", sipRef, snapshot = RoutingSnapshot(listOf(sim1), listOf(registering)), policy = forceOff)
        )
    }

    @Test
    fun emergencyForceOff_errorSip_rejectedNotOnline() {
        val errorSip = sipLine(state = RoutingRegistrationState.ERROR, detail = "SIP 403 Forbidden")
        assertEquals(
            RoutingOutcome.Rejected(
                RoutingRejection.SipAccountNotOnline(
                    accountLabel = "Local PBX",
                    state = RoutingRegistrationState.ERROR,
                    detail = "SIP 403 Forbidden"
                )
            ),
            routePure("911", sipRef, snapshot = RoutingSnapshot(listOf(sim1), listOf(errorSip)), policy = forceOff)
        )
    }

    @Test
    fun emergencyForceOff_unregisteredSip_rejectedNotOnline() {
        val unregistered = sipLine(state = RoutingRegistrationState.UNREGISTERED, detail = "")
        assertEquals(
            RoutingOutcome.Rejected(
                RoutingRejection.SipAccountNotOnline(
                    accountLabel = "Local PBX",
                    state = RoutingRegistrationState.UNREGISTERED,
                    detail = ""
                )
            ),
            routePure("112", sipRef, snapshot = RoutingSnapshot(listOf(sim1), listOf(unregistered)), policy = forceOff)
        )
    }

    @Test
    fun emergencyForceOff_noLine_rejectedNoLineSelected() {
        assertEquals(
            RoutingOutcome.Rejected(RoutingRejection.NoLineSelected),
            routePure("112", RoutingLineRef.None, policy = forceOff)
        )
    }

    @Test
    fun emergencyForceOn_noLine_routesEmergencyCellular() {
        assertEquals(
            RoutingOutcome.EmergencyCellular(preferredSim = sim1, number = "112"),
            routePure("112", RoutingLineRef.None, policy = forceOn)
        )
    }

    @Test
    fun unknownSim_normal_rejectedSimUnavailableWithoutFallback() {
        // G (restricted/unknown SIM audit): no restricted-SIM state in the router.
        // An unknown/vanished SIM present alongside another SIM fails closed;
        // it must never fall back to sim1/sim2 or SIP.
        val goneSimRef = RoutingLineRef.SimRef(storageKey = "sim:svc|sim_gone", handleId = "sim_gone")
        assertEquals(
            RoutingOutcome.Rejected(RoutingRejection.SimUnavailable(requestedHandleId = "sim_gone")),
            routePure("+12025550199", goneSimRef)
        )
    }

    @Test
    fun unknownSim_emergencyForceOn_routesEmergencyCellularViaFirstSim() {
        // Preserved current policy: emergency force-on with a SIM ref that is not
        // found falls through to EmergencyCellular(first SIM), not SimUnavailable.
        val goneSimRef = RoutingLineRef.SimRef(storageKey = "sim:svc|sim_gone", handleId = "sim_gone")
        assertEquals(
            RoutingOutcome.EmergencyCellular(preferredSim = sim1, number = "112"),
            routePure("112", goneSimRef)
        )
    }

    @Test
    fun disabledSip_rejectedSipAccountDisabled() {
        val disabled = sipLine(enabled = false)
        assertEquals(
            RoutingOutcome.Rejected(RoutingRejection.SipAccountDisabled(accountLabel = "Local PBX")),
            routePure("200", sipRef, snapshot = RoutingSnapshot(listOf(sim1), listOf(disabled)))
        )
    }

    @Test
    fun missingSip_rejectedSipAccountNotFound() {
        assertEquals(
            RoutingOutcome.Rejected(RoutingRejection.SipAccountNotFound(accountId = "deleted_sip")),
            routePure("200", RoutingLineRef.SipRef(accountId = "deleted_sip"))
        )
    }

    @Test
    fun sipUrisOnSim_rejectedInvalidNumberForSim() {
        for (input in listOf("alice@x.com", "sip:200@x", "sips:a@b")) {
            assertEquals(
                "input=$input",
                RoutingOutcome.Rejected(RoutingRejection.InvalidNumberForSim(number = input)),
                routePure(input, sim1Ref)
            )
        }
    }

    @Test
    fun vanityAndBareLettersOnSim_rejectedInvalidNumberForSim() {
        for (input in listOf("1-800-FLOWERS", "doug", "FLOWERS")) {
            assertEquals(
                "input=$input",
                RoutingOutcome.Rejected(RoutingRejection.InvalidNumberForSim(number = input)),
                routePure(input, sim1Ref)
            )
        }
    }

    @Test
    fun telPrefixesOnSim_areStrippedBeforeDialing() {
        assertEquals(
            RoutingOutcome.Cellular(sim = sim1, number = "+12025550100", isEmergency = false),
            routePure("tel:+12025550100", sim1Ref)
        )
        assertEquals(
            RoutingOutcome.Cellular(sim = sim1, number = "+12025550101", isEmergency = false),
            routePure("TEL:+12025550101", sim1Ref)
        )
    }

    @Test
    fun ussdOnSim_preservedAndNotEmergency() {
        // Candidate "*101#" is not in the fake detector set, so force-on must not hijack it.
        assertEquals(
            RoutingOutcome.Cellular(sim = sim1, number = "*101#", isEmergency = false),
            routePure("*101#", sim1Ref)
        )
    }

    @Test
    fun ussdOnSip_expandsToSipUriWithoutBypass() {
        assertEquals(
            RoutingOutcome.SipCall(
                accountId = sipOnline.accountId,
                accountLabel = sipOnline.effectiveLabel,
                target = "sip:*101#@192.168.1.10",
                bypassTelecomForEmergency = false
            ),
            routePure("*101#", sipRef)
        )
    }

    @Test
    fun dashesOnlyOnSim_rejectedEmptyNumber() {
        assertEquals(
            RoutingOutcome.Rejected(RoutingRejection.EmptyNumber),
            routePure("---", sim1Ref)
        )
    }

    @Test
    fun emojiOnlyOnSim_rejectedEmptyNumber() {
        assertEquals(
            RoutingOutcome.Rejected(RoutingRejection.EmptyNumber),
            routePure("📞", sim1Ref)
        )
    }

    @Test
    fun invisibleBidiOnly_rejectedEmptyNumber() {
        assertEquals(
            RoutingOutcome.Rejected(RoutingRejection.EmptyNumber),
            routePure("\u200B\u200E\u200F\u202A\u202C\uFEFF  ", sim1Ref)
        )
    }

    @Test
    fun invalidSipTargetWithTrailingWords_rejectedIllegalCharacter() {
        // SipTarget: target domain "acme.com extra" contains whitespace -> ILLEGAL_CHARACTER.
        assertEquals(
            RoutingOutcome.Rejected(
                RoutingRejection.InvalidSipTarget(
                    input = "alice@acme.com extra",
                    reason = SipTarget.InvalidReason.ILLEGAL_CHARACTER
                )
            ),
            routePure("alice@acme.com extra", sipRef)
        )
    }

    @Test
    fun sipTargetMissingUser_rejectedMissingUser() {
        // SipTarget: '@' present with empty user -> MISSING_USER (checked before domain).
        assertEquals(
            RoutingOutcome.Rejected(
                RoutingRejection.InvalidSipTarget(
                    input = "@pbx.local",
                    reason = SipTarget.InvalidReason.MISSING_USER
                )
            ),
            routePure("@pbx.local", sipRef)
        )
    }

    @Test
    fun sipTargetMissingDomain_rejectedMissingDomain() {
        assertEquals(
            RoutingOutcome.Rejected(
                RoutingRejection.InvalidSipTarget(
                    input = "alice@",
                    reason = SipTarget.InvalidReason.MISSING_DOMAIN
                )
            ),
            routePure("alice@", sipRef)
        )
    }

    @Test
    fun numericOnEmptyDomainSip_rejectedMissingLocalDomain() {
        // SipTarget numeric branch: domain empty -> MISSING_LOCAL_DOMAIN.
        val noDomainSip = sipLine(domain = "")
        assertEquals(
            RoutingOutcome.Rejected(
                RoutingRejection.InvalidSipTarget(
                    input = "200",
                    reason = SipTarget.InvalidReason.MISSING_LOCAL_DOMAIN
                )
            ),
            routePure("200", sipRef, snapshot = RoutingSnapshot(listOf(sim1), listOf(noDomainSip)))
        )
    }

    @Test
    fun bareNameOnSip_expandsToAccountDomain() {
        assertEquals(
            RoutingOutcome.SipCall(
                accountId = sipOnline.accountId,
                accountLabel = sipOnline.effectiveLabel,
                target = "sip:doug@192.168.1.10",
                bypassTelecomForEmergency = false
            ),
            routePure("doug", sipRef)
        )
    }

    @Test
    fun numericExtensionOnSip_expandsToAccountDomain() {
        assertEquals(
            RoutingOutcome.SipCall(
                accountId = sipOnline.accountId,
                accountLabel = sipOnline.effectiveLabel,
                target = "sip:200@192.168.1.10",
                bypassTelecomForEmergency = false
            ),
            routePure("200", sipRef)
        )
    }

    @Test
    fun sipAndSipsUrisOnSip_preserved() {
        for (input in listOf("sip:alice@acme.com", "sips:alice@acme.com")) {
            assertEquals(
                "input=$input",
                RoutingOutcome.SipCall(
                    accountId = sipOnline.accountId,
                    accountLabel = sipOnline.effectiveLabel,
                    target = input,
                    bypassTelecomForEmergency = false
                ),
                routePure(input, sipRef)
            )
        }
    }

    @Test
    fun normalCellularNumberOnSim_stripsFormatting() {
        assertEquals(
            RoutingOutcome.Cellular(sim = sim1, number = "+12025550199", isEmergency = false),
            routePure("+1 (202) 555-0199", sim1Ref)
        )
    }

    // =========================================================================
    // B. validateSelectedLine / isLineSelectable / RoutingSnapshot helpers
    // =========================================================================

    @Test
    fun validateSelectedLine_vanishedSim_returnsNone() {
        val lines = RoutingSnapshot(sims = listOf(sim2), sips = emptyList())
        assertEquals(
            RoutingLineRef.None,
            RoutingPolicyEngine.validateSelectedLine(sim1Ref, lines, hasEverSelectedLine = true)
        )
    }

    @Test
    fun validateSelectedLine_disabledSip_returnsNone() {
        val lines = RoutingSnapshot(sims = listOf(sim1), sips = listOf(sipLine(enabled = false)))
        assertEquals(
            RoutingLineRef.None,
            RoutingPolicyEngine.validateSelectedLine(sipRef, lines, hasEverSelectedLine = true)
        )
    }

    @Test
    fun validateSelectedLine_firstRunSingleSim_autoSelects() {
        val lines = RoutingSnapshot(sims = listOf(sim1), sips = emptyList())
        assertEquals(
            sim1Ref,
            RoutingPolicyEngine.validateSelectedLine(RoutingLineRef.None, lines, hasEverSelectedLine = false)
        )
    }

    @Test
    fun validateSelectedLine_firstRunSingleEnabledSip_autoSelects() {
        val lines = RoutingSnapshot(sims = emptyList(), sips = listOf(sipOnline))
        assertEquals(
            sipRef,
            RoutingPolicyEngine.validateSelectedLine(RoutingLineRef.None, lines, hasEverSelectedLine = false)
        )
    }

    @Test
    fun validateSelectedLine_firstRunSimPlusDisabledSip_autoSelectsSim() {
        // Disabled SIPs do not count as selectable, so this is still exactly one line.
        val lines = RoutingSnapshot(sims = listOf(sim1), sips = listOf(sipLine(enabled = false)))
        assertEquals(
            sim1Ref,
            RoutingPolicyEngine.validateSelectedLine(RoutingLineRef.None, lines, hasEverSelectedLine = false)
        )
    }

    @Test
    fun validateSelectedLine_firstRunMultiple_returnsNone() {
        assertEquals(
            RoutingLineRef.None,
            RoutingPolicyEngine.validateSelectedLine(RoutingLineRef.None, fullSnapshot, hasEverSelectedLine = false)
        )
    }

    @Test
    fun validateSelectedLine_hasEverSelectedNoneSingle_returnsNone() {
        val lines = RoutingSnapshot(sims = listOf(sim1), sips = emptyList())
        assertEquals(
            RoutingLineRef.None,
            RoutingPolicyEngine.validateSelectedLine(RoutingLineRef.None, lines, hasEverSelectedLine = true)
        )
    }

    @Test
    fun validateSelectedLine_stillValidCurrent_returnedUnchanged() {
        assertEquals(
            sim2Ref,
            RoutingPolicyEngine.validateSelectedLine(sim2Ref, fullSnapshot, hasEverSelectedLine = true)
        )
    }

    @Test
    fun isLineSelectable_presentSimAndEnabledOfflineSip_true() {
        assertTrue(RoutingPolicyEngine.isLineSelectable(sim1Ref, fullSnapshot))
        assertTrue(
            RoutingPolicyEngine.isLineSelectable(
                RoutingLineRef.SipRef(accountId = sipOfflineError.accountId),
                fullSnapshot
            )
        )
    }

    @Test
    fun isLineSelectable_disabledSip_false() {
        val lines = RoutingSnapshot(sims = listOf(sim1), sips = listOf(sipLine(enabled = false)))
        assertFalse(RoutingPolicyEngine.isLineSelectable(sipRef, lines))
    }

    @Test
    fun isLineSelectable_missingLinesAndNone_false() {
        assertFalse(RoutingPolicyEngine.isLineSelectable(RoutingLineRef.None, fullSnapshot))
        assertFalse(
            RoutingPolicyEngine.isLineSelectable(
                RoutingLineRef.SipRef(accountId = "deleted_sip"),
                fullSnapshot
            )
        )
        assertFalse(
            RoutingPolicyEngine.isLineSelectable(
                RoutingLineRef.SimRef(storageKey = "sim:svc|sim_gone", handleId = "sim_gone"),
                fullSnapshot
            )
        )
    }

    @Test
    fun routingSnapshot_enabledSipsAndFinders() {
        val disabled = sipLine(accountId = "sip_disabled", enabled = false, label = "Disabled")
        val snapshot = RoutingSnapshot(sims = listOf(sim1), sips = listOf(sipOnline, disabled))
        assertEquals(listOf(sipOnline), snapshot.enabledSips)
        assertEquals(sim1, snapshot.findSim(sim1.storageKey))
        assertEquals(sipOnline, snapshot.findSip(sipOnline.accountId))
        assertNull(snapshot.findSim("sim:svc|sim_gone"))
        assertNull(snapshot.findSip("deleted_sip"))
    }

    // =========================================================================
    // C. resolveListTap (pure)
    // =========================================================================

    private fun resolveTapPure(
        number: String,
        kind: RoutingTapKind,
        rememberedLine: RoutingLineRef?,
        currentSelectedLine: RoutingLineRef,
        snapshot: RoutingSnapshot = fullSnapshot,
        policy: RoutingPolicyInput = forceOn
    ): RoutingTapOutcome = RoutingPolicyEngine.resolveListTap(
        number = number,
        kind = kind,
        rememberedLine = rememberedLine,
        currentSelectedLine = currentSelectedLine,
        lines = snapshot,
        policy = policy,
        isEmergencyNumber = isEmergencyNumber
    )

    @Test
    fun resolveListTap_emergencyForceOnCurrentSip_dialNull() {
        assertEquals(
            RoutingTapOutcome.Dial(null),
            resolveTapPure("112", RoutingTapKind.CONTACT, rememberedLine = null, currentSelectedLine = sipRef)
        )
    }

    @Test
    fun resolveListTap_emergencyForceOnCurrentSim_dialsThatSim() {
        assertEquals(
            RoutingTapOutcome.Dial(sim2Ref),
            resolveTapPure("112", RoutingTapKind.CONTACT, rememberedLine = null, currentSelectedLine = sim2Ref)
        )
    }

    @Test
    fun resolveListTap_emergencyForceOnCurrentSimVanished_dialNull() {
        val lines = RoutingSnapshot(sims = listOf(sim2), sips = listOf(sipOnline))
        assertEquals(
            RoutingTapOutcome.Dial(null),
            resolveTapPure("112", RoutingTapKind.CONTACT, rememberedLine = null, currentSelectedLine = sim1Ref, snapshot = lines)
        )
    }

    @Test
    fun resolveListTap_forceOffPinnedFavorite_honored() {
        assertEquals(
            RoutingTapOutcome.Dial(sipRef),
            resolveTapPure(
                "205", RoutingTapKind.FAVORITE,
                rememberedLine = sipRef,
                currentSelectedLine = sim1Ref,
                policy = forceOff
            )
        )
    }

    @Test
    fun resolveListTap_pinnedFavoriteBeatsAlwaysAsk() {
        val policy = RoutingPolicyInput(listTapBehavior = RoutingListTapBehavior.ALWAYS_ASK)
        assertEquals(
            RoutingTapOutcome.Dial(sipRef),
            resolveTapPure(
                "205", RoutingTapKind.FAVORITE,
                rememberedLine = sipRef,
                currentSelectedLine = sim1Ref,
                policy = policy
            )
        )
    }

    @Test
    fun resolveListTap_pinnedFavoriteGoneOrDisabled_askUser() {
        val policy = RoutingPolicyInput(listTapBehavior = RoutingListTapBehavior.ALWAYS_ASK)
        assertEquals(
            RoutingTapOutcome.AskUser,
            resolveTapPure(
                "205", RoutingTapKind.FAVORITE,
                rememberedLine = RoutingLineRef.SipRef(accountId = "deleted_sip"),
                currentSelectedLine = sim1Ref,
                policy = policy
            )
        )
        val disabledLines = RoutingSnapshot(sims = listOf(sim1), sips = listOf(sipLine(enabled = false)))
        assertEquals(
            RoutingTapOutcome.AskUser,
            resolveTapPure(
                "205", RoutingTapKind.FAVORITE,
                rememberedLine = sipRef,
                currentSelectedLine = sim1Ref,
                snapshot = disabledLines,
                policy = policy
            )
        )
    }

    @Test
    fun resolveListTap_alwaysAskRecentAndContact_askUser() {
        val policy = RoutingPolicyInput(listTapBehavior = RoutingListTapBehavior.ALWAYS_ASK)
        assertEquals(
            RoutingTapOutcome.AskUser,
            resolveTapPure(
                "+12025550104", RoutingTapKind.RECENT,
                rememberedLine = sim1Ref,
                currentSelectedLine = sim1Ref,
                policy = policy
            )
        )
        assertEquals(
            RoutingTapOutcome.AskUser,
            resolveTapPure(
                "+12025550104", RoutingTapKind.CONTACT,
                rememberedLine = null,
                currentSelectedLine = sim1Ref,
                policy = policy
            )
        )
    }

    @Test
    fun resolveListTap_alwaysSelectedLine_usesCurrentOverRemembered() {
        val policy = RoutingPolicyInput(listTapBehavior = RoutingListTapBehavior.ALWAYS_SELECTED_LINE)
        assertEquals(
            RoutingTapOutcome.Dial(sim2Ref),
            resolveTapPure(
                "305", RoutingTapKind.RECENT,
                rememberedLine = sipRef,
                currentSelectedLine = sim2Ref,
                policy = policy
            )
        )
    }

    @Test
    fun resolveListTap_smartRecentRememberedValid_dialsRemembered() {
        assertEquals(
            RoutingTapOutcome.Dial(sipRef),
            resolveTapPure(
                "305", RoutingTapKind.RECENT,
                rememberedLine = sipRef,
                currentSelectedLine = sim1Ref
            )
        )
    }

    @Test
    fun resolveListTap_smartRememberedVanished_askUserNeverCurrentSimFallback() {
        val goneSimRef = RoutingLineRef.SimRef(storageKey = "sim:svc|sim_gone", handleId = "sim_gone")
        assertEquals(
            RoutingTapOutcome.AskUser,
            resolveTapPure(
                "305", RoutingTapKind.RECENT,
                rememberedLine = RoutingLineRef.SipRef(accountId = "deleted_sip"),
                currentSelectedLine = sim1Ref
            )
        )
        assertEquals(
            RoutingTapOutcome.AskUser,
            resolveTapPure(
                "+12025550104", RoutingTapKind.RECENT,
                rememberedLine = goneSimRef,
                currentSelectedLine = sim1Ref
            )
        )
    }

    @Test
    fun resolveListTap_smartFavoriteUnpinnedAndRecentUnpinned_useCurrent() {
        assertEquals(
            RoutingTapOutcome.Dial(sipRef),
            resolveTapPure(
                "205", RoutingTapKind.FAVORITE,
                rememberedLine = null,
                currentSelectedLine = sipRef
            )
        )
        assertEquals(
            RoutingTapOutcome.Dial(sim1Ref),
            resolveTapPure(
                "305", RoutingTapKind.RECENT,
                rememberedLine = null,
                currentSelectedLine = sim1Ref
            )
        )
    }

    @Test
    fun resolveListTap_smartContact_usesCurrent() {
        assertEquals(
            RoutingTapOutcome.Dial(sim1Ref),
            resolveTapPure(
                "+12025550104", RoutingTapKind.CONTACT,
                rememberedLine = null,
                currentSelectedLine = sim1Ref
            )
        )
    }

    @Test
    fun resolveListTap_smartCurrentVanished_askUser() {
        val goneSimRef = RoutingLineRef.SimRef(storageKey = "sim:svc|sim_gone", handleId = "sim_gone")
        assertEquals(
            RoutingTapOutcome.AskUser,
            resolveTapPure(
                "+12025550104", RoutingTapKind.CONTACT,
                rememberedLine = null,
                currentSelectedLine = goneSimRef
            )
        )
        assertEquals(
            RoutingTapOutcome.AskUser,
            resolveTapPure(
                "205", RoutingTapKind.FAVORITE,
                rememberedLine = null,
                currentSelectedLine = goneSimRef
            )
        )
    }

    // =========================================================================
    // D. DialStringNormalizer units
    // =========================================================================

    @Test
    fun stripInvisibleBidi_removesBidiAndZeroWidthSet() {
        // One representative from each stripped range in the current implementation:
        // U+200B..U+200F, U+202A..U+202E, U+2066..U+2069, U+FEFF, U+061C.
        val input = "a\u200Bb\u200Cc\u200Dd\u200Ee\u200Ff\u202Ag\u202Bh\u202Ci\u202Dj\u202E" +
            "k\u2066l\u2067m\u2068n\u2069o\uFEFFp\u061Cq"
        assertEquals("abcdefghijklmnopq", DialStringNormalizer.stripInvisibleBidi(input))
        assertEquals("112", DialStringNormalizer.stripInvisibleBidi("\u200E112\u202C"))
    }

    @Test
    fun normalizeUnicodeDigits_convertsArabicPersianFullWidth() {
        assertEquals("112", DialStringNormalizer.normalizeUnicodeDigits("\u0661\u0661\u0662")) // Arabic-Indic
        assertEquals("112", DialStringNormalizer.normalizeUnicodeDigits("\u06F1\u06F1\u06F2")) // Persian
        assertEquals("112", DialStringNormalizer.normalizeUnicodeDigits("\uFF11\uFF11\uFF12")) // full-width
        assertEquals("*101#", DialStringNormalizer.normalizeUnicodeDigits("*\u0661\u0660\u0661#"))
    }

    @Test
    fun extractEmergencyCandidate_stripsUriPrefixes() {
        assertEquals("112", DialStringNormalizer.extractEmergencyCandidate("tel:112"))
        assertEquals("112", DialStringNormalizer.extractEmergencyCandidate("TEL:112"))
        assertEquals("112", DialStringNormalizer.extractEmergencyCandidate("sip:112@pbx.local"))
        assertEquals("911", DialStringNormalizer.extractEmergencyCandidate("sips:911@pbx.local"))
        // Per current impl: tel: stripped, then only digits/+*# survive ('-' dropped).
        assertEquals("+1112", DialStringNormalizer.extractEmergencyCandidate("tel:+1-112"))
    }

    @Test
    fun extractEmergencyCandidate_stopsAtAtAndSemicolonAndKeepsSymbols() {
        assertEquals("112", DialStringNormalizer.extractEmergencyCandidate("112@pbx.local"))
        assertEquals("112", DialStringNormalizer.extractEmergencyCandidate("112;phone-context=example"))
        assertEquals("*101#", DialStringNormalizer.extractEmergencyCandidate("*101#"))
        assertEquals("+911", DialStringNormalizer.extractEmergencyCandidate("+911"))
        assertEquals("", DialStringNormalizer.extractEmergencyCandidate("alice@pbx.local"))
        // Digits inside an alphabetic SIP name are a name, not a dialed number;
        // a pause/wait character ends the leading dial segment.
        assertEquals("", DialStringNormalizer.extractEmergencyCandidate("sip:office911@pbx.local"))
        assertEquals("911", DialStringNormalizer.extractEmergencyCandidate("911,123"))
        assertEquals("911", DialStringNormalizer.extractEmergencyCandidate("911p123"))
    }

    @Test
    fun normalizeCellularNumber_stripsFormattingKeepsCommaSemicolonAndTelPrefix() {
        assertEquals(
            "+12025550199,123;456",
            DialStringNormalizer.normalizeCellularNumber("+1 (202) 555-0199,123;456")
        )
        assertEquals("+12025550100", DialStringNormalizer.normalizeCellularNumber("tel:+12025550100"))
        assertEquals("+12025550100", DialStringNormalizer.normalizeCellularNumber("TEL:+12025550100"))
        assertEquals("*101#", DialStringNormalizer.normalizeCellularNumber("*\u0661\u0660\u0661#"))
    }

    @Test
    fun isSipUriFormat_sipSchemesAndAtTruePlainAndTelFalse() {
        // Current impl: trimmed lowercase starts with sip:/sips: or contains '@'.
        assertTrue(DialStringNormalizer.isSipUriFormat("sip:200@pbx.local"))
        assertTrue(DialStringNormalizer.isSipUriFormat("SIPS:alice@acme.com"))
        assertTrue(DialStringNormalizer.isSipUriFormat("alice@acme.com"))
        assertTrue(DialStringNormalizer.isSipUriFormat(" sip:200@x "))
        assertFalse(DialStringNormalizer.isSipUriFormat("112"))
        assertFalse(DialStringNormalizer.isSipUriFormat("+12025550100"))
        assertFalse(DialStringNormalizer.isSipUriFormat("tel:112"))
        assertFalse(DialStringNormalizer.isSipUriFormat("TEL:112"))
    }

    // =========================================================================
    // E. Adapter parity via existing CallRouter API (small spot-check set)
    // =========================================================================

    private val adapterSim1Id = CallLineId.Sim("com.android.phone", "com.android.phone.TelephonyConnectionService", "sim_sub_1", 0)
    private val adapterSim1 = SimLineDescriptor(adapterSim1Id, 0, "Carrier A")
    private val adapterSipOnline = SipLineDescriptor(
        accountId = "sip_pbx_1",
        displayName = "Local PBX",
        username = "101",
        domain = "192.168.1.10",
        enabled = true,
        registrationState = RegistrationState.REGISTERED,
        registrationDetail = "OK"
    )
    private val adapterSipOffline = SipLineDescriptor(
        accountId = "sip_zadarma_2",
        displayName = "Zadarma",
        username = "202",
        domain = "sip.zadarma.com",
        enabled = true,
        registrationState = RegistrationState.ERROR,
        registrationDetail = "SIP 403 Forbidden"
    )
    private val adapterLines = AvailableLinesSnapshot(
        sims = listOf(adapterSim1),
        sips = listOf(adapterSipOnline, adapterSipOffline)
    )
    private val adapterDetector = EmergencyNumberDetector { it in emergencyNumbers }

    @Test
    fun adapter_emergencyOnSipSelected_placesEmergencyCellular() {
        val result = CallRouter.route(
            rawNumber = "112",
            requestedLine = adapterSipOnline.id,
            lines = adapterLines,
            policy = RoutingPolicy(forceEmergencyViaSim = true),
            emergencyDetector = adapterDetector
        )
        val decision = (result as RouteResult.Proceed).decision as RouteDecision.PlaceEmergencyCellular
        assertEquals(adapterSim1, decision.preferredSim)
        assertEquals("112", decision.number)
    }

    @Test
    fun adapter_unknownSim_rejectedSimUnavailable() {
        val result = CallRouter.route(
            rawNumber = "+12025550199",
            requestedLine = CallLineId.Sim("com.android.phone", "com.android.phone.TelephonyConnectionService", "sim_gone", 0),
            lines = adapterLines,
            policy = RoutingPolicy(),
            emergencyDetector = adapterDetector
        )
        assertEquals(RouteResult.Rejected(RouteError.SimUnavailable("sim_gone")), result)
    }

    @Test
    fun adapter_offlineSip_rejectedSipAccountNotOnline() {
        val result = CallRouter.route(
            rawNumber = "200",
            requestedLine = adapterSipOffline.id,
            lines = adapterLines,
            policy = RoutingPolicy(),
            emergencyDetector = adapterDetector
        )
        assertEquals(
            RouteResult.Rejected(
                RouteError.SipAccountNotOnline(
                    accountLabel = "Zadarma",
                    state = RegistrationState.ERROR,
                    detail = "SIP 403 Forbidden"
                )
            ),
            result
        )
    }

    @Test
    fun adapter_helperDelegationSpotChecks() {
        assertEquals("112", CallRouter.normalizeUnicodeDigits("\u0661\u0661\u0662"))
        assertEquals("112", CallRouter.extractEmergencyCandidate("sip:112@pbx.local"))
    }

    // =========================================================================
    // F. Determinism of the pure engine
    // =========================================================================

    @Test
    fun determinism_identicalPureRouteCalls_produceEqualOutcomes() {
        val cellularFirst = routePure("+12025550199", sim1Ref)
        val cellularSecond = routePure("+12025550199", sim1Ref)
        assertEquals(cellularFirst, cellularSecond)

        val sipFirst = routePure("200", sipRef)
        val sipSecond = routePure("200", sipRef)
        assertEquals(sipFirst, sipSecond)

        val rejectedFirst = routePure("200", RoutingLineRef.SipRef(accountId = "deleted_sip"))
        val rejectedSecond = routePure("200", RoutingLineRef.SipRef(accountId = "deleted_sip"))
        assertEquals(rejectedFirst, rejectedSecond)
    }
}
