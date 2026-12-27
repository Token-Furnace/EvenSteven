package org.evensteven.phone.ui

import org.evensteven.phone.R
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.LineTransportKind
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SipLineDescriptor
import org.evensteven.phone.routing.CallRouter
import org.evensteven.phone.routing.EmergencyNumberDetector
import org.evensteven.phone.routing.RouteDecision
import org.evensteven.phone.routing.RouteError
import org.evensteven.phone.routing.RouteResult
import org.evensteven.phone.routing.RoutingPolicy
import org.evensteven.phone.ui.components.linePickerContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #27 display slice: the pure content model consumed by
 * [org.evensteven.phone.ui.components.LinePickerDialog].
 *
 * The picker can only display lines already present in [AvailableLinesSnapshot]
 * (qualified SIM inventory + SIP accounts), and the same set must be what the
 * router accepts for placement. Companion strict-error display coverage lives in
 * [StrictRouteErrorDisplayTest]; selected-line-removal routing is covered in
 * core-routing's CallRouterTest.
 */
class LinePickerDialogContentTest {

    private val sim1Id = CallLineId.Sim("com.android.phone", "com.android.phone.TelephonyConnectionService", "sim_sub_1", 0)
    private val sim2Id = CallLineId.Sim("com.android.phone", "com.android.phone.TelephonyConnectionService", "sim_sub_2", 0)
    private val sip1Id = CallLineId.Sip("sip_pbx_1")
    private val sipDisabledId = CallLineId.Sip("sip_disabled")

    private val sim1 = SimLineDescriptor(sim1Id, 0, "Carrier A", customName = "Personal")
    private val sim2 = SimLineDescriptor(sim2Id, 1, "Carrier B", customName = "Work")

    private val sipOnline = SipLineDescriptor(
        accountId = sip1Id.accountId,
        displayName = "Local PBX",
        username = "101",
        domain = "192.168.1.10",
        enabled = true,
        registrationState = RegistrationState.REGISTERED,
        registrationDetail = "OK"
    )
    private val sipDisabled = SipLineDescriptor(
        accountId = sipDisabledId.accountId,
        displayName = "Old PBX",
        username = "202",
        domain = "old.invalid",
        enabled = false,
        registrationState = RegistrationState.UNREGISTERED
    )

    private val fullLines = AvailableLinesSnapshot(
        sims = listOf(sim1, sim2),
        sips = listOf(sipOnline, sipDisabled)
    )

    private val emergencyDetector = EmergencyNumberDetector { it in setOf("112", "911") }

    @Test
    fun twoActiveSims_bothOffered_andBothSelectable() {
        val content = linePickerContent(fullLines)
        assertEquals(listOf(sim1, sim2), content.visibleSims)
        for (sim in content.visibleSims) {
            assertTrue(
                "picker line ${sim.id} must be accepted by placement",
                CallRouter.isLineSelectable(sim.id, fullLines)
            )
        }
    }

    @Test
    fun disabledSip_neverOffered_andNeverSelectable() {
        val content = linePickerContent(fullLines)
        assertEquals(listOf(sipOnline), content.enabledSips)
        // The disabled account is in the snapshot but is neither displayed nor placeable.
        assertTrue(fullLines.sips.any { it.id == sipDisabledId })
        assertTrue(content.enabledSips.none { it.id == sipDisabledId })
        assertTrue(!CallRouter.isLineSelectable(sipDisabledId, fullLines))
    }

    @Test
    fun everyOfferedLine_isSelectableForPlacement_sameQualifiedSet() {
        val content = linePickerContent(fullLines)
        val offered = content.visibleSims.map { it.id } + content.enabledSips.map { it.id }
        val selectable = fullLines.sims.map { it.id } +
            fullLines.enabledSips.map { it.id }
        assertEquals(selectable.toSet(), offered.toSet())
        for (line in offered) {
            assertTrue("offered line $line must be selectable", CallRouter.isLineSelectable(line, fullLines))
        }
        for (line in fullLines.sips.filter { !it.enabled }.map { it.id }) {
            assertTrue("non-offered line $line must not be selectable", !CallRouter.isLineSelectable(line, fullLines))
        }
    }

    @Test
    fun sipFilter_hidesSims_andShowsSipNeededMessageWhenNoSipAccount() {
        val simOnly = AvailableLinesSnapshot(sims = listOf(sim1), sips = emptyList())
        val content = linePickerContent(simOnly, LineTransportKind.SIP)
        assertTrue(content.visibleSims.isEmpty())
        assertTrue(content.enabledSips.isEmpty())
        assertEquals(R.string.sip_uri_needs_sip_line, content.emptyMessageRes)
    }

    @Test
    fun simFilter_hidesSips_andShowsNoLinesMessageWhenNoSim() {
        val sipOnly = AvailableLinesSnapshot(sims = emptyList(), sips = listOf(sipOnline))
        val content = linePickerContent(sipOnly, LineTransportKind.SIM)
        assertTrue(content.visibleSims.isEmpty())
        assertTrue(content.enabledSips.isEmpty())
        assertEquals(R.string.no_lines_available, content.emptyMessageRes)
    }

    @Test
    fun noFilter_withLines_showsNoEmptyMessage() {
        assertNull(linePickerContent(fullLines).emptyMessageRes)
    }

    @Test
    fun nothingAvailable_showsNoLinesMessage() {
        val empty = AvailableLinesSnapshot(sims = emptyList(), sips = emptyList())
        assertEquals(R.string.no_lines_available, linePickerContent(empty).emptyMessageRes)
    }

    @Test
    fun sipFilter_withSip_showsSipOnly_andNoEmptyMessage() {
        val content = linePickerContent(fullLines, LineTransportKind.SIP)
        assertTrue(content.visibleSims.isEmpty())
        assertEquals(listOf(sipOnline), content.enabledSips)
        assertNull(content.emptyMessageRes)
    }

    @Test
    fun pickedLineDisappearsBeforePlacement_rejectsUnavailable_andLeavesOtherLinesUntouched() {
        val picked = linePickerContent(fullLines).visibleSims.first { it.id == sim1Id }
        // The selected SIM vanishes between picker display and placement.
        val remaining = fullLines.copy(sims = listOf(sim2))

        val result = CallRouter.route(
            rawNumber = "12345",
            requestedLine = picked.id,
            lines = remaining,
            policy = RoutingPolicy(),
            emergencyDetector = emergencyDetector
        )
        assertEquals(RouteResult.Rejected(RouteError.SimUnavailable(sim1Id.handleId)), result)
        assertTrue("vanished line must produce no placement decision", result !is RouteResult.Proceed)

        // Other lines are untouched: the same snapshot still routes exactly to them.
        assertEquals(
            RouteResult.Proceed(RouteDecision.PlaceCellularCall(sim2, "12345", false)),
            CallRouter.route("12345", sim2Id, remaining, RoutingPolicy(), emergencyDetector)
        )
        assertEquals(
            RouteResult.Proceed(RouteDecision.PlaceSipCall(sip1Id.accountId, "Local PBX", "sip:12345@192.168.1.10", false)),
            CallRouter.route("12345", sip1Id, remaining, RoutingPolicy(), emergencyDetector)
        )
    }

    @Test
    fun pickedLineDisappearsBeforePlacement_emergencyPathStillProceeds() {
        val remaining = AvailableLinesSnapshot(sims = listOf(sim2), sips = emptyList())
        val result = CallRouter.route("911", sim1Id, remaining, RoutingPolicy(), emergencyDetector)
        assertEquals(
            RouteResult.Proceed(RouteDecision.PlaceEmergencyCellular(sim2, "911")),
            result
        )
    }

    // Issue #1262 planner change (2): a video call's line picker lists only the
    // lines that can actually do video, so no pick can land on an incapable line.
    private val videoOffSip = sipOnline.copy(accountId = "sip_video_off", videoEnabled = false)
    private val mixedVideoLines = AvailableLinesSnapshot(
        sims = listOf(sim1, sim2),
        sips = listOf(sipOnline, videoOffSip)
    )

    @Test
    fun videoPicker_listsOnlyCapableSips_andKeepsSims() {
        val content = linePickerContent(mixedVideoLines, withVideo = true)
        assertEquals(listOf(sipOnline), content.enabledSips)
        assertEquals(listOf(sim1, sim2), content.visibleSims)
    }

    @Test
    fun audioPicker_withVideoFalse_listsEveryEnabledSip() {
        val content = linePickerContent(mixedVideoLines, withVideo = false)
        assertEquals(listOf(sipOnline, videoOffSip), content.enabledSips)
    }

    @Test
    fun videoPicker_sipFilter_allIncapable_showsNeedsSipLineMessage() {
        val onlyIncapable = AvailableLinesSnapshot(sims = emptyList(), sips = listOf(videoOffSip))
        val content = linePickerContent(onlyIncapable, LineTransportKind.SIP, withVideo = true)
        assertTrue(content.enabledSips.isEmpty())
        assertEquals(R.string.sip_uri_needs_sip_line, content.emptyMessageRes)
    }

    @Test
    fun videoPicker_simFilter_stillHidesEverySip() {
        val content = linePickerContent(mixedVideoLines, LineTransportKind.SIM, withVideo = true)
        assertTrue(content.enabledSips.isEmpty())
        assertEquals(listOf(sim1, sim2), content.visibleSims)
    }
}
