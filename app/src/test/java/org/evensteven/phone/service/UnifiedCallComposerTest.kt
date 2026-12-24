package org.evensteven.phone.service

import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallProtection
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.LocalHoldState
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.ScreeningNote
import org.evensteven.phone.model.SecondaryCallInfo
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.UnifiedCallState
import org.evensteven.phone.model.protection
import org.evensteven.phone.screening.CallAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavioral regressions for the pure unified-call helpers extracted from
 * UnifiedCallCoordinator (formerly inline combine / dedupe / swap / guard logic).
 * APIs mirror Peer1's extracted files in this package.
 */
class UnifiedCallComposerTest {

    // ------------------------------------------------------------------ helpers

    private fun sipCall(
        callId: String = "sip-1",
        phase: CallPhase = CallPhase.ACTIVE,
        isIncoming: Boolean = false
    ): UnifiedCallInfo = UnifiedCallInfo(
        callId = callId,
        transportType = CallTransportType.SIP,
        lineId = CallLineId.Sip("acc-1"),
        lineLabel = "Office SIP",
        remoteNumber = "+1555000101",
        remoteName = "Sip Remote",
        isIncoming = isIncoming,
        phase = phase
    )

    private fun cellCall(
        callId: String = "cell-1",
        phase: CallPhase = CallPhase.ACTIVE,
        isIncoming: Boolean = false,
        callerNameAllowsName: Boolean = true
    ): UnifiedCallInfo = UnifiedCallInfo(
        callId = callId,
        transportType = CallTransportType.CELLULAR,
        lineId = CallLineId.Sim("com.example", "com.example.Telephony", "handle-1", 0),
        lineLabel = "Personal SIM",
        remoteNumber = "+1555000102",
        remoteName = "Cell Remote",
        isIncoming = isIncoming,
        phase = phase,
        callerNameAllowsName = callerNameAllowsName
    )

    private fun secondaryOf(
        call: UnifiedCallInfo,
        transport: CallTransportType
    ): SecondaryCallInfo = SecondaryCallInfo(
        callId = call.callId,
        transportType = transport,
        remoteName = call.remoteName,
        remoteNumber = call.remoteNumber,
        phase = call.phase,
        lineLabel = call.lineLabel
    )

    private fun sipAccount(id: String = "acc-1", enabled: Boolean = true): SipAccount = SipAccount(
        id = id,
        displayName = "Office",
        username = "alice",
        password = "secret",
        domain = "example.com",
        enabled = enabled
    )

    private fun simDescriptor(
        component: String = "com.example.Telephony",
        handle: String = "handle-1"
    ): SimLineDescriptor = SimLineDescriptor(
        id = CallLineId.Sim("com.example", component, handle, 0),
        slotIndex = 0,
        systemLabel = "Carrier A"
    )

    // =========================================================================
    // UnifiedCallComposer.compose
    // =========================================================================

    @Test
    fun compose_cellOnly_keepsCellSecondary() {
        val cell = cellCall(phase = CallPhase.ACTIVE)
        val cellSecondary = secondaryOf(
            cellCall(callId = "cell-2", phase = CallPhase.ON_HOLD),
            CallTransportType.CELLULAR
        )

        val state = UnifiedCallComposer.compose(cell, cellSecondary, null)

        assertEquals(cell, state.primaryCall)
        assertEquals(cellSecondary, state.secondaryCall)
    }

    @Test
    fun compose_cellOnlyWithoutSecondary_secondaryStaysNull() {
        val cell = cellCall(phase = CallPhase.DIALING)

        val state = UnifiedCallComposer.compose(cell, null, null)

        assertEquals(cell, state.primaryCall)
        assertNull(state.secondaryCall)
    }

    @Test
    fun compose_sipOnly_primaryIsSipAndNoSecondary() {
        val sip = sipCall(phase = CallPhase.DIALING)

        val state = UnifiedCallComposer.compose(null, null, sip)

        assertEquals(sip, state.primaryCall)
        assertNull(state.secondaryCall)
    }

    @Test
    fun compose_none_emptyState() {
        val state = UnifiedCallComposer.compose(null, null, null)

        assertNull(state.primaryCall)
        assertNull(state.secondaryCall)
        assertFalse(state.hasActiveCall)
    }

    @Test
    fun compose_both_sipIncomingCellActive_primarySipSecondaryCellular() {
        val cell = cellCall(phase = CallPhase.ACTIVE)
        val sip = sipCall(phase = CallPhase.INCOMING, isIncoming = true)

        val state = UnifiedCallComposer.compose(cell, null, sip)

        assertEquals(sip, state.primaryCall)
        val secondary = state.secondaryCall
        assertEquals("cell-1", secondary?.callId)
        assertEquals(CallTransportType.CELLULAR, secondary?.transportType)
        assertEquals("Cell Remote", secondary?.remoteName)
        assertEquals("+1555000102", secondary?.remoteNumber)
        assertEquals(CallPhase.ACTIVE, secondary?.phase)
        assertEquals("Personal SIM", secondary?.lineLabel)
    }

    @Test
    fun compose_both_sipIncomingCellIncoming_primaryCellularSecondarySip() {
        // Original code: SIP only wins when cellular is NOT incoming.
        // Both incoming -> cellular stays primary, SIP is secondary.
        val cell = cellCall(phase = CallPhase.INCOMING, isIncoming = true)
        val sip = sipCall(phase = CallPhase.INCOMING, isIncoming = true)

        val state = UnifiedCallComposer.compose(cell, null, sip)

        assertEquals(cell, state.primaryCall)
        val secondary = state.secondaryCall
        assertEquals("sip-1", secondary?.callId)
        assertEquals(CallTransportType.SIP, secondary?.transportType)
        assertEquals(CallPhase.INCOMING, secondary?.phase)
    }

    @Test
    fun compose_both_sipActiveCellActive_primaryCellular() {
        val cell = cellCall(phase = CallPhase.ACTIVE)
        val sip = sipCall(phase = CallPhase.ACTIVE)

        val state = UnifiedCallComposer.compose(cell, null, sip)

        assertEquals(cell, state.primaryCall)
        assertEquals("sip-1", state.secondaryCall?.callId)
        assertEquals(CallTransportType.SIP, state.secondaryCall?.transportType)
        assertEquals(CallPhase.ACTIVE, state.secondaryCall?.phase)
    }

    // #449 regression: after a swap the held cellular leg stayed primary, so a
    // second Swap re-ran CELLULAR_HOLD_SIP_UNHOLD and left both legs ACTIVE.
    @Test
    fun compose_cellHeldSipActive_primarySipSoNextSwapTargetsCellular() {
        val cell = cellCall(phase = CallPhase.ON_HOLD)
        val sip = sipCall(phase = CallPhase.ACTIVE)

        val state = UnifiedCallComposer.compose(cell, null, sip)

        assertEquals("sip-1", state.primaryCall?.callId)
        assertEquals(CallTransportType.SIP, state.primaryCall?.transportType)
        assertEquals("cell-1", state.secondaryCall?.callId)
        assertEquals(CallTransportType.CELLULAR, state.secondaryCall?.transportType)
        assertEquals(CallPhase.ON_HOLD, state.secondaryCall?.phase)
    }

    @Test
    fun compose_sipHeldCellActive_primaryCellular() {
        val cell = cellCall(phase = CallPhase.ACTIVE)
        val sip = sipCall(phase = CallPhase.ON_HOLD)

        val state = UnifiedCallComposer.compose(cell, null, sip)

        assertEquals("cell-1", state.primaryCall?.callId)
        assertEquals(CallTransportType.CELLULAR, state.primaryCall?.transportType)
        assertEquals("sip-1", state.secondaryCall?.callId)
        assertEquals(CallPhase.ON_HOLD, state.secondaryCall?.phase)
    }

    @Test
    fun compose_doubleSwap_alternatesWhichTransportIsPrimary() {
        // Swap #1 result: cellular held, SIP active -> SIP must be primary.
        val afterSwap1 = UnifiedCallComposer.compose(
            cellCall(phase = CallPhase.ON_HOLD),
            null,
            sipCall(phase = CallPhase.ACTIVE)
        )
        assertEquals("sip-1", afterSwap1.primaryCall?.callId)
        assertEquals(
            SwapAction.SIP_HOLD_CELLULAR_TOGGLE,
            UnifiedCallActionPlanner.planSwap(
                afterSwap1.primaryCall?.transportType,
                afterSwap1.secondaryCall?.transportType
            )
        )

        // Swap #2 result: SIP held, cellular active -> cellular must be primary again.
        val afterSwap2 = UnifiedCallComposer.compose(
            cellCall(phase = CallPhase.ACTIVE),
            null,
            sipCall(phase = CallPhase.ON_HOLD)
        )
        assertEquals("cell-1", afterSwap2.primaryCall?.callId)
        assertEquals(
            SwapAction.CELLULAR_HOLD_SIP_UNHOLD,
            UnifiedCallActionPlanner.planSwap(
                afterSwap2.primaryCall?.transportType,
                afterSwap2.secondaryCall?.transportType
            )
        )
    }

    @Test
    fun compose_both_sipDialingCellRinging_primaryCellular() {
        val cell = cellCall(phase = CallPhase.RINGING)
        val sip = sipCall(phase = CallPhase.DIALING)

        val state = UnifiedCallComposer.compose(cell, null, sip)

        assertEquals(cell, state.primaryCall)
        assertEquals(CallPhase.DIALING, state.secondaryCall?.phase)
        assertEquals(CallTransportType.SIP, state.secondaryCall?.transportType)
    }

    @Test
    fun compose_both_sipIncomingCellDialing_primarySip() {
        val cell = cellCall(phase = CallPhase.DIALING)
        val sip = sipCall(phase = CallPhase.INCOMING, isIncoming = true)

        val state = UnifiedCallComposer.compose(cell, null, sip)

        assertEquals(sip, state.primaryCall)
        assertEquals(CallTransportType.CELLULAR, state.secondaryCall?.transportType)
        assertEquals(CallPhase.DIALING, state.secondaryCall?.phase)
    }

    // #1050: both legs ringing — Swap flips which call is primary via
    // ringingFrontCallId; honoured only while both legs still ring.
    @Test
    fun compose_bothRinging_defaultPrimaryCellular() {
        val cell = cellCall(phase = CallPhase.INCOMING)
        val sip = sipCall(phase = CallPhase.INCOMING, isIncoming = true)

        val state = UnifiedCallComposer.compose(cell, null, sip)

        assertEquals("cell-1", state.primaryCall?.callId)
        assertEquals("sip-1", state.secondaryCall?.callId)
    }

    @Test
    fun compose_bothRinging_frontSip_primarySip() {
        val cell = cellCall(phase = CallPhase.INCOMING)
        val sip = sipCall(phase = CallPhase.INCOMING, isIncoming = true)

        val state = UnifiedCallComposer.compose(cell, null, sip, ringingFrontCallId = "sip-1")

        assertEquals("sip-1", state.primaryCall?.callId)
        assertEquals(CallTransportType.SIP, state.primaryCall?.transportType)
        assertEquals("cell-1", state.secondaryCall?.callId)
        assertEquals(CallTransportType.CELLULAR, state.secondaryCall?.transportType)
    }

    @Test
    fun compose_bothRinging_frontCellular_primaryCellular() {
        val cell = cellCall(phase = CallPhase.INCOMING)
        val sip = sipCall(phase = CallPhase.INCOMING, isIncoming = true)

        val state = UnifiedCallComposer.compose(cell, null, sip, ringingFrontCallId = "cell-1")

        assertEquals("cell-1", state.primaryCall?.callId)
        assertEquals("sip-1", state.secondaryCall?.callId)
    }

    @Test
    fun compose_bothRinging_staleFrontId_fallsBackToDefault() {
        val cell = cellCall(phase = CallPhase.INCOMING)
        val sip = sipCall(phase = CallPhase.INCOMING, isIncoming = true)

        val state = UnifiedCallComposer.compose(cell, null, sip, ringingFrontCallId = "gone")

        assertEquals("cell-1", state.primaryCall?.callId)
    }

    @Test
    fun compose_frontIgnoredOnceSipAnswered() {
        // Front id honoured only while BOTH legs ring; once SIP answers
        // the ordinary rules take over (cellular ringing stays primary
        // only via the else branch — front must not lift it).
        val cell = cellCall(phase = CallPhase.INCOMING)
        val sip = sipCall(phase = CallPhase.ACTIVE)

        val state = UnifiedCallComposer.compose(cell, null, sip, ringingFrontCallId = "sip-1")

        assertEquals("cell-1", state.primaryCall?.callId)
        assertEquals("sip-1", state.secondaryCall?.callId)
    }

    @Test
    fun compose_carriesDerivedSipHoldControls() {
        val active = sipCall(phase = CallPhase.ACTIVE)
        val activeState = UnifiedCallComposer.compose(null, null, active)
        assertTrue(activeState.primaryCall!!.canHold)
        assertFalse(activeState.primaryCall!!.holdPending)

        val pending = active.copy(localHold = LocalHoldState.PENDING_HOLD)
        val pendingState = UnifiedCallComposer.compose(null, null, pending)
        assertFalse(pendingState.primaryCall!!.canHold)
        assertTrue(pendingState.primaryCall!!.holdPending)
    }

    @Test
    fun sipAsSecondary_mapsEveryFieldFromSipCall() {
        val sip = sipCall(callId = "sip-9", phase = CallPhase.ON_HOLD)

        val secondary = UnifiedCallComposer.sipAsSecondary(sip)

        assertEquals("sip-9", secondary.callId)
        assertEquals(CallTransportType.SIP, secondary.transportType)
        assertEquals("Sip Remote", secondary.remoteName)
        assertEquals("+1555000101", secondary.remoteNumber)
        assertEquals(CallPhase.ON_HOLD, secondary.phase)
        assertEquals("Office SIP", secondary.lineLabel)
    }

    @Test
    fun cellularAsSecondary_mapsEveryFieldFromCellularCall() {
        val cell = cellCall(callId = "cell-9", phase = CallPhase.RINGING)

        val secondary = UnifiedCallComposer.cellularAsSecondary(cell)

        assertEquals("cell-9", secondary.callId)
        assertEquals(CallTransportType.CELLULAR, secondary.transportType)
        assertEquals("Cell Remote", secondary.remoteName)
        assertEquals("+1555000102", secondary.remoteNumber)
        assertEquals(CallPhase.RINGING, secondary.phase)
        assertEquals("Personal SIM", secondary.lineLabel)
        assertTrue(secondary.callerNameAllowsName)
    }

    @Test
    fun cellularAsSecondary_propagatesCallerNamePresentationGate() {
        // Issue #29/#30: a restricted caller-name presentation on the
        // cellular primary must survive demotion to the secondary slot.
        val cell = cellCall(callId = "cell-10", callerNameAllowsName = false)

        val secondary = UnifiedCallComposer.cellularAsSecondary(cell)

        assertFalse(secondary.callerNameAllowsName)
    }

    // =========================================================================
    // UnifiedCallComposer.buildAvailableLines
    // =========================================================================

    @Test
    fun buildAvailableLines_statusMissing_unregisteredWithEmptyDetail() {
        val account = sipAccount()

        val snapshot = UnifiedCallComposer.buildAvailableLines(
            emptyList(),
            listOf(account),
            emptyMap()
        )

        assertEquals(1, snapshot.sips.size)
        val descriptor = snapshot.sips.single()
        assertEquals("acc-1", descriptor.accountId)
        assertEquals("Office", descriptor.displayName)
        assertEquals("alice", descriptor.username)
        assertEquals("example.com", descriptor.domain)
        assertTrue(descriptor.enabled)
        assertEquals(RegistrationState.UNREGISTERED, descriptor.registrationState)
        assertEquals("", descriptor.registrationDetail)
    }

    @Test
    fun buildAvailableLines_statusRegistering_detailPreserved() {
        val account = sipAccount()
        val statuses = mapOf(
            "acc-1" to AccountStatus("acc-1", RegistrationState.REGISTERING, "resolving pbx.example.com")
        )

        val snapshot = UnifiedCallComposer.buildAvailableLines(
            emptyList(),
            listOf(account),
            statuses
        )

        val descriptor = snapshot.sips.single()
        assertEquals(RegistrationState.REGISTERING, descriptor.registrationState)
        assertEquals("resolving pbx.example.com", descriptor.registrationDetail)
    }

    @Test
    fun buildAvailableLines_statusRegistered_passedThrough() {
        val account = sipAccount()
        val statuses = mapOf(
            "acc-1" to AccountStatus("acc-1", RegistrationState.REGISTERED, "")
        )

        val snapshot = UnifiedCallComposer.buildAvailableLines(
            emptyList(),
            listOf(account),
            statuses
        )

        assertEquals(RegistrationState.REGISTERED, snapshot.sips.single().registrationState)
        assertEquals("", snapshot.sips.single().registrationDetail)
    }

    @Test
    fun buildAvailableLines_disabledAccount_stillListedWithEnabledFalse() {
        val disabled = sipAccount(id = "acc-disabled", enabled = false)
        val statuses = mapOf(
            "acc-disabled" to AccountStatus("acc-disabled", RegistrationState.REGISTERED, "")
        )

        val snapshot = UnifiedCallComposer.buildAvailableLines(
            emptyList(),
            listOf(disabled),
            statuses
        )

        assertEquals(1, snapshot.sips.size)
        assertFalse(snapshot.sips.single().enabled)
        assertEquals("acc-disabled", snapshot.sips.single().accountId)
    }

    @Test
    fun buildAvailableLines_simsPassedThroughUnchanged() {
        val sims = listOf(simDescriptor(), simDescriptor(handle = "handle-2"))

        val snapshot = UnifiedCallComposer.buildAvailableLines(sims, emptyList(), emptyMap())

        assertEquals(sims, snapshot.sims)
        assertTrue(snapshot.sips.isEmpty())
    }

    @Test
    fun buildAvailableLines_emptyInputs_emptySnapshot() {
        val snapshot = UnifiedCallComposer.buildAvailableLines(emptyList(), emptyList(), emptyMap())

        assertTrue(snapshot.sims.isEmpty())
        assertTrue(snapshot.sips.isEmpty())
    }

    @Test
    fun buildAvailableLines_eachAccountResolvesItsOwnStatusById() {
        val first = sipAccount(id = "acc-1")
        val second = sipAccount(id = "acc-2")
        val statuses = mapOf(
            "acc-2" to AccountStatus("acc-2", RegistrationState.ERROR, "SIP 403 Forbidden"),
            "acc-unknown" to AccountStatus("acc-unknown", RegistrationState.REGISTERED, "")
        )

        val snapshot = UnifiedCallComposer.buildAvailableLines(
            emptyList(),
            listOf(first, second),
            statuses
        )

        assertEquals(2, snapshot.sips.size)
        assertEquals(RegistrationState.UNREGISTERED, snapshot.sips[0].registrationState)
        assertEquals("", snapshot.sips[0].registrationDetail)
        assertEquals(RegistrationState.ERROR, snapshot.sips[1].registrationState)
        assertEquals("SIP 403 Forbidden", snapshot.sips[1].registrationDetail)
    }

    // =========================================================================
    // CallPlacementGuard
    // dedupeKey(rawNumber, requestedLineStorageKey, withVideo)
    // isDuplicate(key, lastKey, lastAtMs, nowMs)
    // =========================================================================

    @Test
    fun dedupeKey_trimsNumber() {
        assertEquals(
            "123||false",
            CallPlacementGuard.dedupeKey("  123  ", null, false)
        )
        assertEquals(
            CallPlacementGuard.dedupeKey("123", null, false),
            CallPlacementGuard.dedupeKey("\t123\n", null, false)
        )
    }

    @Test
    fun dedupeKey_nullLine_usesEmptyLineSegment() {
        assertEquals("123||true", CallPlacementGuard.dedupeKey("123", null, true))
    }

    @Test
    fun dedupeKey_includesSipLineStorageKey() {
        assertEquals(
            "123|sip:acc-1|false",
            CallPlacementGuard.dedupeKey("123", CallLineId.Sip("acc-1").storageKey, false)
        )
    }

    @Test
    fun dedupeKey_includesSimLineStorageKey() {
        val line = CallLineId.Sim("com.example", "com.example.Telephony", "handle-1", 0)

        assertTrue(line.storageKey.startsWith("sim2:"))
        assertEquals(
            "123|" + line.storageKey + "|false",
            CallPlacementGuard.dedupeKey("123", line.storageKey, false)
        )
    }

    @Test
    fun dedupeKey_distinguishesLineAndVideo() {
        val base = CallPlacementGuard.dedupeKey("123", "sip:acc-1", false)

        assertFalse(base == CallPlacementGuard.dedupeKey("123", "sip:acc-2", false))
        assertFalse(base == CallPlacementGuard.dedupeKey("123", "sip:acc-1", true))
        assertFalse(base == CallPlacementGuard.dedupeKey("124", "sip:acc-1", false))
        assertFalse(
            base == CallPlacementGuard.dedupeKey(
                "123",
                "sim:com.example.Telephony|handle-1",
                false
            )
        )
    }

    @Test
    fun isDuplicate_sameKey799ms_true() {
        assertTrue(CallPlacementGuard.isDuplicate("k", "k", 1_000L, 1_799L))
        assertTrue(CallPlacementGuard.isDuplicate("k", "k", 1_000L, 1_000L))
    }

    @Test
    fun isDuplicate_sameKey800msAndBeyond_false() {
        assertFalse(CallPlacementGuard.isDuplicate("k", "k", 1_000L, 1_800L))
        assertFalse(CallPlacementGuard.isDuplicate("k", "k", 1_000L, 1_801L))
        assertFalse(CallPlacementGuard.isDuplicate("k", "k", 1_000L, 5_000L))
    }

    @Test
    fun isDuplicate_differentKey_falseEvenWithinWindow() {
        assertFalse(CallPlacementGuard.isDuplicate("k2", "k1", 1_000L, 1_100L))
    }

    @Test
    fun isDuplicate_nullLastKey_false() {
        assertFalse(CallPlacementGuard.isDuplicate("k", null, 1_000L, 1_100L))
        assertFalse(CallPlacementGuard.isDuplicate("k", null, 0L, 0L))
    }

    @Test
    fun isPendingExpired_exactly10000ms_false() {
        assertFalse(CallPlacementGuard.isPendingExpired(1_000L, 11_000L))
        assertFalse(CallPlacementGuard.isPendingExpired(1_000L, 10_999L))
        assertFalse(CallPlacementGuard.isPendingExpired(1_000L, 1_000L))
    }

    @Test
    fun isPendingExpired_10001msAndBeyond_true() {
        assertTrue(CallPlacementGuard.isPendingExpired(1_000L, 11_001L))
        assertTrue(CallPlacementGuard.isPendingExpired(1_000L, 60_000L))
    }

    // =========================================================================
    // UnifiedCallActionPlanner.resolveTransport
    // resolveTransport(callId, sipCallId, cellularPrimaryId, cellularSecondaryId, primaryTransport)
    // =========================================================================

    @Test
    fun resolveTransport_blankTargetCannotMatchEmptySlots() {
        for (id in listOf("", " ")) {
            assertNull(UnifiedCallActionPlanner.resolveTransport(id, id, id, id, CallTransportType.SIP))
        }
    }

    @Test
    fun resolveTransport_hintCannotAuthorizeStaleOrMismatchedTarget() {
        for (hint in CallTransportType.entries) {
            assertNull(UnifiedCallActionPlanner.resolveTransport("gone", "sip", "cell", null, hint, hint))
        }
        val cell = CallTransportType.CELLULAR
        assertNull(UnifiedCallActionPlanner.resolveTransport("sip", "sip", "cell", null, cell, cell))
        assertEquals(cell, UnifiedCallActionPlanner.resolveTransport("second", "sip", "cell", "second", null, cell))
    }

    @Test
    fun resolveTransport_sipMatch_returnsSip() {
        assertEquals(
            CallTransportType.SIP,
            UnifiedCallActionPlanner.resolveTransport("sip-1", "sip-1", null, null, null)
        )
    }

    @Test
    fun resolveTransport_cellPrimaryMatch_returnsCellular() {
        assertEquals(
            CallTransportType.CELLULAR,
            UnifiedCallActionPlanner.resolveTransport("cell-1", null, "cell-1", null, null)
        )
    }

    @Test
    fun resolveTransport_cellSecondaryMatch_returnsCellular() {
        assertEquals(
            CallTransportType.CELLULAR,
            UnifiedCallActionPlanner.resolveTransport("cell-2", null, null, "cell-2", null)
        )
    }

    @Test
    fun resolveTransport_sipMatchWins_evenWhenPrimaryIsCellular() {
        assertEquals(
            CallTransportType.SIP,
            UnifiedCallActionPlanner.resolveTransport(
                "sip-1", "sip-1", "cell-1", null, CallTransportType.CELLULAR
            )
        )
    }

    // Main-side fail-closed change (43f0f8c): an unknown non-null id must not
    // fall back to the primary call's transport; only a null id does that.
    @Test
    fun resolveTransport_unknownId_doesNotUsePrimaryCellularTransport() {
        assertNull(
            UnifiedCallActionPlanner.resolveTransport(
                "no-such-call", "sip-1", "cell-1", null, CallTransportType.CELLULAR
            )
        )
    }

    @Test
    fun resolveTransport_unknownId_doesNotUsePrimarySipTransport() {
        assertNull(
            UnifiedCallActionPlanner.resolveTransport(
                "no-such-call", null, null, null, CallTransportType.SIP
            )
        )
    }

    @Test
    fun resolveTransport_nullCallId_usesPrimaryTransport() {
        assertEquals(
            CallTransportType.CELLULAR,
            UnifiedCallActionPlanner.resolveTransport(
                null, "sip-1", "cell-1", null, CallTransportType.CELLULAR
            )
        )
        assertEquals(
            CallTransportType.SIP,
            UnifiedCallActionPlanner.resolveTransport(
                null, null, null, null, CallTransportType.SIP
            )
        )
    }

    @Test
    fun resolveTransport_noMatchAndNoPrimary_returnsNull() {
        assertNull(
            UnifiedCallActionPlanner.resolveTransport("no-such-call", null, null, null, null)
        )
        assertNull(UnifiedCallActionPlanner.resolveTransport(null, null, null, null, null))
    }

    // =========================================================================
    // UnifiedCallActionPlanner.planSwap(primaryTransport, secondaryTransport)
    // =========================================================================

    @Test
    fun planSwap_cellularCellular_cellularSwap() {
        assertEquals(
            SwapAction.CELLULAR_SWAP,
            UnifiedCallActionPlanner.planSwap(
                CallTransportType.CELLULAR, CallTransportType.CELLULAR
            )
        )
    }

    @Test
    fun planSwap_cellularPrimarySipSecondary_holdsCellularAndUnholdsSip() {
        assertEquals(
            SwapAction.CELLULAR_HOLD_SIP_UNHOLD,
            UnifiedCallActionPlanner.planSwap(
                CallTransportType.CELLULAR, CallTransportType.SIP
            )
        )
    }

    @Test
    fun planSwap_sipPrimaryCellularSecondary_holdsSipAndTogglesCellular() {
        assertEquals(
            SwapAction.SIP_HOLD_CELLULAR_TOGGLE,
            UnifiedCallActionPlanner.planSwap(
                CallTransportType.SIP, CallTransportType.CELLULAR
            )
        )
    }

    @Test
    fun planSwap_sipSip_none() {
        // #1056: SIP+SIP swap is now planned (was NONE — the button did
        // nothing); an INCOMING secondary still cannot be swapped.
        assertEquals(
            SwapAction.SIP_SWAP,
            UnifiedCallActionPlanner.planSwap(CallTransportType.SIP, CallTransportType.SIP)
        )
        assertEquals(
            SwapAction.NONE,
            UnifiedCallActionPlanner.planSwap(
                CallTransportType.SIP, CallTransportType.SIP, CallPhase.INCOMING
            )
        )
        assertEquals(
            SwapAction.SIP_SWAP,
            UnifiedCallActionPlanner.planSwap(
                CallTransportType.SIP, CallTransportType.SIP, CallPhase.ON_HOLD
            )
        )
    }

    @Test
    fun planSwap_bothRinging_flipsRingingFront() {
        // #1050: both legs ringing (any transport pair, INCOMING or
        // outgoing RINGING) -> flip-only action, never hold/resume.
        assertEquals(
            SwapAction.FLIP_RINGING_FRONT,
            UnifiedCallActionPlanner.planSwap(
                CallTransportType.CELLULAR, CallTransportType.SIP,
                secondaryPhase = CallPhase.INCOMING, primaryPhase = CallPhase.INCOMING
            )
        )
        assertEquals(
            SwapAction.FLIP_RINGING_FRONT,
            UnifiedCallActionPlanner.planSwap(
                CallTransportType.SIP, CallTransportType.SIP,
                secondaryPhase = CallPhase.INCOMING, primaryPhase = CallPhase.INCOMING
            )
        )
        assertEquals(
            SwapAction.FLIP_RINGING_FRONT,
            UnifiedCallActionPlanner.planSwap(
                CallTransportType.SIP, CallTransportType.CELLULAR,
                secondaryPhase = CallPhase.INCOMING, primaryPhase = CallPhase.RINGING
            )
        )
    }

    @Test
    fun planSwap_singleRingingLeg_none() {
        // #1050: exactly one ringing leg -> never plan hold/resume onto
        // or from it (RINGING phase included, both directions).
        assertEquals(
            SwapAction.NONE,
            UnifiedCallActionPlanner.planSwap(
                CallTransportType.CELLULAR, CallTransportType.SIP,
                secondaryPhase = CallPhase.RINGING, primaryPhase = CallPhase.ACTIVE
            )
        )
        assertEquals(
            SwapAction.NONE,
            UnifiedCallActionPlanner.planSwap(
                CallTransportType.SIP, CallTransportType.SIP,
                secondaryPhase = CallPhase.RINGING, primaryPhase = CallPhase.ACTIVE
            )
        )
        assertEquals(
            SwapAction.NONE,
            UnifiedCallActionPlanner.planSwap(
                CallTransportType.SIP, CallTransportType.SIP,
                secondaryPhase = CallPhase.ON_HOLD, primaryPhase = CallPhase.RINGING
            )
        )
        assertEquals(
            SwapAction.NONE,
            UnifiedCallActionPlanner.planSwap(
                CallTransportType.SIP, CallTransportType.CELLULAR,
                secondaryPhase = CallPhase.ON_HOLD, primaryPhase = CallPhase.INCOMING
            )
        )
    }

    @Test
    fun planSwap_nullPrimary_none() {
        assertEquals(
            SwapAction.NONE,
            UnifiedCallActionPlanner.planSwap(null, CallTransportType.CELLULAR)
        )
        assertEquals(
            SwapAction.NONE,
            UnifiedCallActionPlanner.planSwap(null, CallTransportType.SIP)
        )
    }

    @Test
    fun planSwap_nullSecondary_none() {
        assertEquals(
            SwapAction.NONE,
            UnifiedCallActionPlanner.planSwap(CallTransportType.CELLULAR, null)
        )
        assertEquals(
            SwapAction.NONE,
            UnifiedCallActionPlanner.planSwap(CallTransportType.SIP, null)
        )
    }

    @Test
    fun planSwap_bothNull_none() {
        assertEquals(
            SwapAction.NONE,
            UnifiedCallActionPlanner.planSwap(null, null)
        )
    }

    // =========================================================================
    // UnifiedCallActionPlanner.planMerge(primary, secondary) — issue #59 fix 1
    // =========================================================================

    private fun mergeLeg(
        transport: CallTransportType = CallTransportType.SIP,
        phase: CallPhase = CallPhase.ACTIVE,
        accountId: String? = "acc-1",
        requiredEncryption: SipMediaEncryption? = SipMediaEncryption.SRTP,
        holdable: Boolean = true
    ): MergeLegDescriptor = UnifiedCallActionPlanner.MergeLegDescriptor(
        transport = transport,
        phase = phase,
        accountId = accountId,
        requiredEncryption = requiredEncryption,
        holdable = holdable
    )

    @Test
    fun planMerge_sipSipStage_secondaryConnectingSameAccountEncryptionHoldable_stage() {
        assertEquals(
            MergeAction.SIP_STAGE,
            UnifiedCallActionPlanner.planMerge(
                mergeLeg(phase = CallPhase.ACTIVE),
                mergeLeg(phase = CallPhase.CONNECTING)
            )
        )
    }

    @Test
    fun planMerge_bothActive_mergeReady() {
        assertEquals(
            MergeAction.SIP_MERGE_READY,
            UnifiedCallActionPlanner.planMerge(
                mergeLeg(phase = CallPhase.ACTIVE),
                mergeLeg(phase = CallPhase.ACTIVE)
            )
        )
    }

    @Test
    fun planMerge_primaryOnHoldSecondaryActive_mergeReady() {
        assertEquals(
            MergeAction.SIP_MERGE_READY,
            UnifiedCallActionPlanner.planMerge(
                mergeLeg(phase = CallPhase.ON_HOLD),
                mergeLeg(phase = CallPhase.ACTIVE)
            )
        )
    }

    @Test
    fun planMerge_mismatchedEncryption_none() {
        assertEquals(
            MergeAction.NONE,
            UnifiedCallActionPlanner.planMerge(
                mergeLeg(requiredEncryption = SipMediaEncryption.SRTP),
                mergeLeg(
                    phase = CallPhase.ACTIVE,
                    requiredEncryption = SipMediaEncryption.DTLS
                )
            )
        )
        assertEquals(
            MergeAction.NONE,
            UnifiedCallActionPlanner.planMerge(
                mergeLeg(requiredEncryption = null),
                mergeLeg(phase = CallPhase.ACTIVE, requiredEncryption = SipMediaEncryption.SRTP)
            )
        )
    }

    @Test
    fun planMerge_bothNullEncryption_stageAllowed() {
        assertEquals(
            MergeAction.SIP_STAGE,
            UnifiedCallActionPlanner.planMerge(
                mergeLeg(requiredEncryption = null),
                mergeLeg(phase = CallPhase.CONNECTING, requiredEncryption = null)
            )
        )
    }

    @Test
    fun planMerge_ringingSecondary_none() {
        for (phase in listOf(CallPhase.RINGING, CallPhase.INCOMING, CallPhase.DIALING)) {
            assertEquals(
                "secondary phase=$phase",
                MergeAction.NONE,
                UnifiedCallActionPlanner.planMerge(
                    mergeLeg(phase = CallPhase.ACTIVE),
                    mergeLeg(phase = phase)
                )
            )
        }
    }

    @Test
    fun planMerge_cellularLeg_none() {
        assertEquals(
            MergeAction.NONE,
            UnifiedCallActionPlanner.planMerge(
                mergeLeg(transport = CallTransportType.CELLULAR),
                mergeLeg(phase = CallPhase.ACTIVE)
            )
        )
        assertEquals(
            MergeAction.NONE,
            UnifiedCallActionPlanner.planMerge(
                mergeLeg(phase = CallPhase.ACTIVE),
                mergeLeg(transport = CallTransportType.CELLULAR, phase = CallPhase.ACTIVE)
            )
        )
    }

    @Test
    fun planMerge_blankOrMismatchedAccount_none() {
        assertEquals(
            MergeAction.NONE,
            UnifiedCallActionPlanner.planMerge(
                mergeLeg(accountId = ""),
                mergeLeg(phase = CallPhase.ACTIVE, accountId = "")
            )
        )
        assertEquals(
            MergeAction.NONE,
            UnifiedCallActionPlanner.planMerge(
                mergeLeg(accountId = "acc-1"),
                mergeLeg(phase = CallPhase.ACTIVE, accountId = " ")
            )
        )
        assertEquals(
            MergeAction.NONE,
            UnifiedCallActionPlanner.planMerge(
                mergeLeg(accountId = null),
                mergeLeg(phase = CallPhase.ACTIVE, accountId = null)
            )
        )
        assertEquals(
            MergeAction.NONE,
            UnifiedCallActionPlanner.planMerge(
                mergeLeg(accountId = "acc-1"),
                mergeLeg(phase = CallPhase.ACTIVE, accountId = "acc-2")
            )
        )
    }

    @Test
    fun planMerge_primaryNotHoldable_none() {
        assertEquals(
            MergeAction.NONE,
            UnifiedCallActionPlanner.planMerge(
                mergeLeg(holdable = false),
                mergeLeg(phase = CallPhase.ACTIVE)
            )
        )
    }

    @Test
    fun planMerge_primaryWrongPhase_none() {
        for (phase in listOf(
            CallPhase.CONNECTING,
            CallPhase.DIALING,
            CallPhase.RINGING,
            CallPhase.INCOMING,
            CallPhase.IDLE,
            CallPhase.ENDED
        )) {
            assertEquals(
                "primary phase=$phase",
                MergeAction.NONE,
                UnifiedCallActionPlanner.planMerge(
                    mergeLeg(phase = phase),
                    mergeLeg(phase = CallPhase.ACTIVE)
                )
            )
        }
    }

    // =========================================================================
    // UnifiedCallActionPlanner.shouldPauseSipOnCellularIncoming(sipPhase, sipIsOnHold)
    // =========================================================================

    @Test
    fun shouldPauseSipOnCellularIncoming_activeNonHold_true() {
        assertTrue(
            UnifiedCallActionPlanner.shouldPauseSipOnCellularIncoming(CallPhase.ACTIVE, false)
        )
    }

    @Test
    fun shouldPauseSipOnCellularIncoming_activeOnHold_false() {
        assertFalse(
            UnifiedCallActionPlanner.shouldPauseSipOnCellularIncoming(CallPhase.ACTIVE, true)
        )
    }

    @Test
    fun shouldPauseSipOnCellularIncoming_nonActivePhases_false() {
        for (phase in listOf(
            CallPhase.DIALING,
            CallPhase.RINGING,
            CallPhase.INCOMING,
            CallPhase.CONNECTING,
            CallPhase.ON_HOLD,
            CallPhase.DISCONNECTING,
            CallPhase.IDLE,
            CallPhase.ENDED
        )) {
            assertFalse(
                "phase=$phase",
                UnifiedCallActionPlanner.shouldPauseSipOnCellularIncoming(phase, false)
            )
        }
    }

    @Test
    fun shouldPauseSipOnCellularIncoming_nullPhase_false() {
        assertFalse(UnifiedCallActionPlanner.shouldPauseSipOnCellularIncoming(null, false))
        assertFalse(UnifiedCallActionPlanner.shouldPauseSipOnCellularIncoming(null, true))
    }

    // =========================================================================
    // UnifiedCallActionPlanner.shouldStopCustomRingback(cellPhase)
    // =========================================================================

    @Test
    fun shouldStopCustomRingback_dialingAndConnecting_false() {
        assertFalse(UnifiedCallActionPlanner.shouldStopCustomRingback(CallPhase.DIALING))
        assertFalse(UnifiedCallActionPlanner.shouldStopCustomRingback(CallPhase.CONNECTING))
    }

    @Test
    fun shouldStopCustomRingback_everyOtherPhase_true() {
        for (phase in listOf(
            CallPhase.RINGING,
            CallPhase.INCOMING,
            CallPhase.ACTIVE,
            CallPhase.ON_HOLD,
            CallPhase.DISCONNECTING,
            CallPhase.IDLE,
            CallPhase.ENDED
        )) {
            assertTrue(
                "phase=$phase",
                UnifiedCallActionPlanner.shouldStopCustomRingback(phase)
            )
        }
    }

    @Test
    fun shouldStopCustomRingback_nullPhase_true() {
        assertTrue(UnifiedCallActionPlanner.shouldStopCustomRingback(null))
    }

    // =========================================================================
    // SipCallGuards.isBusyForOutgoing(sipActiveExists, pendingCountAfterPrune)
    // =========================================================================

    @Test
    fun isBusyForOutgoing_noActiveNoPending_false() {
        assertFalse(SipCallGuards.isBusyForOutgoing(false, 0))
    }

    @Test
    fun isBusyForOutgoing_activeCall_true() {
        assertTrue(SipCallGuards.isBusyForOutgoing(true, 0))
    }

    @Test
    fun isBusyForOutgoing_pendingOnly_true() {
        assertTrue(SipCallGuards.isBusyForOutgoing(false, 1))
        assertTrue(SipCallGuards.isBusyForOutgoing(false, 3))
    }

    @Test
    fun isBusyForOutgoing_activeAndPending_true() {
        assertTrue(SipCallGuards.isBusyForOutgoing(true, 2))
    }

    @Test
    fun isBusyForIncoming_onlyWhenActiveExists() {
        assertTrue(SipCallGuards.isBusyForIncoming(true))
        assertFalse(SipCallGuards.isBusyForIncoming(false))
    }

    // #449: a live cellular leg must also make incoming SIP busy.
    @Test
    fun isBusyForIncoming_crossTransportActiveExists_true() {
        assertTrue(SipCallGuards.isBusyForIncoming(sipActiveExists = false, crossTransportActiveExists = true))
        assertTrue(SipCallGuards.isBusyForIncoming(sipActiveExists = true, crossTransportActiveExists = true))
        assertFalse(SipCallGuards.isBusyForIncoming(sipActiveExists = false, crossTransportActiveExists = false))
    }

    // #59 fix-4 staging: busy guard must decline when any SIP leg exists (primary or secondary).
    @Test
    fun isBusyForIncoming_trueWhenSecondaryLegExists() {
        val primaryExists = false
        val secondaryExists = true
        assertTrue(SipCallGuards.isBusyForIncoming(primaryExists || secondaryExists))
    }

    @Test
    fun planMerge_fix4_stageAllowed_sameAccountEncryptionHoldablePrimary() {
        val primary = mergeLeg(
            transport = CallTransportType.SIP,
            phase = CallPhase.ACTIVE,
            accountId = "acc-1",
            requiredEncryption = SipMediaEncryption.SRTP,
            holdable = true
        )
        val candidateSecondLeg = mergeLeg(
            transport = CallTransportType.SIP,
            phase = CallPhase.CONNECTING,
            accountId = "acc-1",
            requiredEncryption = SipMediaEncryption.SRTP,
            holdable = false
        )
        assertEquals(MergeAction.SIP_STAGE, UnifiedCallActionPlanner.planMerge(primary, candidateSecondLeg))
    }

    @Test
    fun planMerge_fix4_mismatchedAccountOrEncryption_refusedBusyPathUnchanged() {
        val primary = mergeLeg(
            phase = CallPhase.ACTIVE,
            accountId = "acc-1",
            requiredEncryption = SipMediaEncryption.SRTP,
            holdable = true
        )
        val mismatchedAccount = mergeLeg(
            phase = CallPhase.CONNECTING,
            accountId = "acc-2",
            requiredEncryption = SipMediaEncryption.SRTP
        )
        val mismatchedEncryption = mergeLeg(
            phase = CallPhase.CONNECTING,
            accountId = "acc-1",
            requiredEncryption = SipMediaEncryption.NONE
        )
        assertEquals(MergeAction.NONE, UnifiedCallActionPlanner.planMerge(primary, mismatchedAccount))
        assertEquals(MergeAction.NONE, UnifiedCallActionPlanner.planMerge(primary, mismatchedEncryption))
        // Predicate NONE means coordinator must keep today's busy refusal (no staging).
        assertTrue(SipCallGuards.isBusyForIncoming(true))
    }

    // =========================================================================
    // SipCallGuards.gateForMessage(accountExists, accountEnabled, status)
    // =========================================================================

    @Test
    fun gateForMessage_missingAccount() {
        assertEquals(
            SipCallGuards.MessageAccountGate.Missing,
            SipCallGuards.gateForMessage(false, false, null)
        )
        assertEquals(
            SipCallGuards.MessageAccountGate.Missing,
            SipCallGuards.gateForMessage(
                false,
                true,
                AccountStatus("acc-1", RegistrationState.REGISTERED, "")
            )
        )
    }

    @Test
    fun gateForMessage_disabledAccount_evenWhenRegistered() {
        assertEquals(
            SipCallGuards.MessageAccountGate.Disabled,
            SipCallGuards.gateForMessage(
                true,
                false,
                AccountStatus("acc-1", RegistrationState.REGISTERED, "")
            )
        )
    }

    @Test
    fun gateForMessage_disabledAccountWithMissingStatus_stillDisabled() {
        assertEquals(
            SipCallGuards.MessageAccountGate.Disabled,
            SipCallGuards.gateForMessage(true, false, null)
        )
    }

    @Test
    fun gateForMessage_enabledUnregistered_notOnline() {
        assertEquals(
            SipCallGuards.MessageAccountGate.NotOnline(RegistrationState.UNREGISTERED, ""),
            SipCallGuards.gateForMessage(
                true,
                true,
                AccountStatus("acc-1", RegistrationState.UNREGISTERED, "")
            )
        )
    }

    @Test
    fun gateForMessage_enabledRegisteringOrError_notOnlineWithDetailPreserved() {
        assertEquals(
            SipCallGuards.MessageAccountGate.NotOnline(RegistrationState.REGISTERING, "trying"),
            SipCallGuards.gateForMessage(
                true,
                true,
                AccountStatus("acc-1", RegistrationState.REGISTERING, "trying")
            )
        )
        assertEquals(
            SipCallGuards.MessageAccountGate.NotOnline(RegistrationState.ERROR, "403"),
            SipCallGuards.gateForMessage(
                true,
                true,
                AccountStatus("acc-1", RegistrationState.ERROR, "403")
            )
        )
    }

    @Test
    fun gateForMessage_enabledWithMissingStatus_fallsBackToUnregisteredNotOnline() {
        // Zero-fallback semantics of the original: a null status is treated as
        // UNREGISTERED (with empty detail), which is not REGISTERED, so the
        // gate stays closed and reports that fallback state.
        val gate = SipCallGuards.gateForMessage(true, true, null)

        assertEquals(
            SipCallGuards.MessageAccountGate.NotOnline(RegistrationState.UNREGISTERED, ""),
            gate
        )
        assertTrue(gate is SipCallGuards.MessageAccountGate.NotOnline)
        assertEquals(
            RegistrationState.UNREGISTERED,
            (gate as SipCallGuards.MessageAccountGate.NotOnline).state
        )
        assertEquals("", gate.detail)
    }

    @Test
    fun gateForMessage_enabledRegistered_ok() {
        assertEquals(
            SipCallGuards.MessageAccountGate.Ok,
            SipCallGuards.gateForMessage(
                true,
                true,
                AccountStatus("acc-1", RegistrationState.REGISTERED, "")
            )
        )
    }

    // =========================================================================
    // SipCallGuards.accountUsableForOutgoing(accountEnabled)
    // =========================================================================

    @Test
    fun accountUsableForOutgoing_nullAccountEnabled_false() {
        // Null models the exact-account lookup finding nothing: no fallback.
        assertFalse(SipCallGuards.accountUsableForOutgoing(null))
    }

    @Test
    fun accountUsableForOutgoing_disabledAccount_false() {
        assertFalse(SipCallGuards.accountUsableForOutgoing(sipAccount(enabled = false).enabled))
    }

    @Test
    fun accountUsableForOutgoing_enabledAccount_true() {
        assertTrue(SipCallGuards.accountUsableForOutgoing(sipAccount(enabled = true).enabled))
    }

    // =========================================================================
    // SipCallGuards.canAcceptIncoming(accountId, enabled)
    // =========================================================================

    @Test
    fun canAcceptIncoming_nullAccountId_false() {
        assertFalse(SipCallGuards.canAcceptIncoming(null, true))
    }

    @Test
    fun canAcceptIncoming_blankAccountId_false() {
        assertFalse(SipCallGuards.canAcceptIncoming("", true))
        assertFalse(SipCallGuards.canAcceptIncoming("   ", true))
    }

    @Test
    fun canAcceptIncoming_disabledAccount_false() {
        assertFalse(SipCallGuards.canAcceptIncoming("acc-1", sipAccount(enabled = false).enabled))
        // Missing account collapses to enabled=false at the call site.
        assertFalse(SipCallGuards.canAcceptIncoming("acc-1", false))
    }

    @Test
    fun canAcceptIncoming_enabledAccount_true() {
        assertTrue(SipCallGuards.canAcceptIncoming("acc-1", sipAccount(enabled = true).enabled))
    }

    // ------------------------------------------------ #1050 swap while ringing

    @Test
    fun `swap with two ringing calls only changes the front call and swaps back`() {
        val cell = cellCall(phase = CallPhase.INCOMING, isIncoming = true)
        val sip = sipCall(phase = CallPhase.INCOMING, isIncoming = true)
        var front: String? = null
        val seen = mutableListOf<String?>()
        repeat(3) {
            val state = UnifiedCallComposer.compose(cell, null, sip, front)
            val primary = state.primaryCall!!
            val secondary = state.secondaryCall!!
            seen += primary.callId
            assertEquals(CallPhase.INCOMING, secondary.phase)
            assertEquals(
                SwapAction.FLIP_RINGING_FRONT,
                UnifiedCallActionPlanner.planSwap(
                    primary.transportType, secondary.transportType,
                    secondaryPhase = secondary.phase, primaryPhase = primary.phase
                )
            )
            front = secondary.callId
        }
        assertEquals(listOf<String?>("cell-1", "sip-1", "cell-1"), seen)
    }

    @Test
    fun `Answer and Decline reach the call in front after a swap`() {
        val cell = cellCall(phase = CallPhase.INCOMING, isIncoming = true)
        val sip = sipCall(phase = CallPhase.INCOMING, isIncoming = true)
        // The buttons pass the id and the transport of the primary call.
        fun target(choice: String?): Pair<String?, CallTransportType?> {
            val shown = UnifiedCallComposer.compose(cell, null, sip, choice).primaryCall!!
            return shown.callId to UnifiedCallActionPlanner.resolveTransport(
                callId = shown.callId,
                sipCallId = sip.callId,
                sipSecondaryCallId = null,
                cellularPrimaryId = cell.callId,
                cellularSecondaryId = null,
                primaryTransport = shown.transportType,
                transportHint = shown.transportType
            )
        }
        assertEquals("cell-1" to CallTransportType.CELLULAR, target(null))
        assertEquals("sip-1" to CallTransportType.SIP, target("sip-1"))
        assertEquals("cell-1" to CallTransportType.CELLULAR, target("cell-1"))
    }

    @Test
    fun `swap never holds or resumes when one of the calls still rings`() {
        val transports = listOf(CallTransportType.CELLULAR, CallTransportType.SIP)
        for (a in transports) for (b in transports) for (other in listOf(CallPhase.ACTIVE, CallPhase.ON_HOLD)) {
            assertEquals(SwapAction.NONE, UnifiedCallActionPlanner.planSwap(a, b, CallPhase.INCOMING, other))
            assertEquals(SwapAction.NONE, UnifiedCallActionPlanner.planSwap(a, b, other, CallPhase.INCOMING))
        }
    }

    @Test
    fun `the front choice ends when one of the two calls is answered or gone`() {
        val cell = cellCall(phase = CallPhase.INCOMING, isIncoming = true)
        val answered = sipCall(phase = CallPhase.ACTIVE, isIncoming = true)
        assertEquals("cell-1", UnifiedCallComposer.compose(cell, null, answered, "sip-1").primaryCall?.callId)
        assertEquals("cell-1", UnifiedCallComposer.compose(cell, null, null, "sip-1").primaryCall?.callId)
        val nextSip = sipCall(callId = "sip-2", phase = CallPhase.INCOMING, isIncoming = true)
        assertEquals("cell-1", UnifiedCallComposer.compose(cell, null, nextSip, "sip-1").primaryCall?.callId)
    }

    // ------------------------------------------------ quiet ringing (main)

    @Test fun `a quietly ringing call is never primary over another call`() {
        val quiet = ScreeningNote(CallAction.SILENT_NOTIFY.key, "WITHHELD")
        val quietCell = cellCall(phase = CallPhase.INCOMING, isIncoming = true).copy(screening = quiet)
        val quietSip = sipCall(phase = CallPhase.INCOMING, isIncoming = true).copy(screening = quiet)
        for (phase in listOf(CallPhase.INCOMING, CallPhase.ACTIVE, CallPhase.ON_HOLD)) {
            val incoming = phase == CallPhase.INCOMING
            val sip = sipCall(phase = phase, isIncoming = incoming)
            assertEquals("sip-1", UnifiedCallComposer.compose(quietCell, null, sip).primaryCall?.callId)
            val cell = cellCall(phase = phase, isIncoming = incoming)
            assertEquals("cell-1", UnifiedCallComposer.compose(cell, null, quietSip).primaryCall?.callId)
        }
    }

    /** #50: the second leg's encryption events land on that leg, so the screen gets it from there. */
    @Test
    fun mergedCallCarriesTheOtherLegsProtection() {
        val secure = sipCall().copy(signalingEncrypted = true, mediaEncryption = SipMediaEncryption.SRTP)
        val plain = sipCall(callId = "sip-2").copy(signalingEncrypted = true)
        val merged = UnifiedCallState(primaryCall = secure.copy(isConference = true))
        assertEquals(
            CallProtection.CALL_UNENCRYPTED,
            merged.withMergedLegProtection(plain).primaryCall?.protection,
        )
        assertEquals(CallProtection.PROTECTED, merged.withMergedLegProtection(null).primaryCall?.protection)
        val separate = UnifiedCallState(primaryCall = secure)
        assertEquals(separate, separate.withMergedLegProtection(plain))
    }
}
