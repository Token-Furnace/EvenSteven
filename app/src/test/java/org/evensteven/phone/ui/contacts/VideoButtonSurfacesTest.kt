package org.evensteven.phone.ui.contacts

import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SipLineDescriptor
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.sip.VideoButtonReason
import org.evensteven.phone.sip.VideoButtonState
import org.evensteven.phone.ui.recentsVideoEligibility
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #750 Part B slice 5: pure video-button eligibility sourcing for the
 * contacts card and the call log. The shared predicate itself is pinned in
 * sip-api; these tests pin how each surface derives its inputs.
 */
class VideoButtonSurfacesTest {

    private val simId = CallLineId.Sim(
        "com.android.phone", "com.android.phone.TelephonyConnectionService", "sim_sub_1", 0,
    )

    private fun sip(
        id: String = "sip-1",
        enabled: Boolean = true,
        registered: Boolean = true,
        video: Boolean = true,
    ) = SipLineDescriptor(
        accountId = id,
        displayName = id,
        username = "u",
        domain = "pbx.example.com",
        enabled = enabled,
        registrationState = if (registered) RegistrationState.REGISTERED else RegistrationState.UNREGISTERED,
        videoEnabled = video,
    )

    private fun lines(
        sips: List<SipLineDescriptor> = listOf(sip()),
        sims: List<SimLineDescriptor> = listOf(SimLineDescriptor(simId, 0, "SIM 1")),
    ) = AvailableLinesSnapshot(sims = sims, sips = sips)

    private fun record(lineId: CallLineId?) = UnifiedCallRecord(
        uniqueKey = "k1",
        transportType = if (lineId is CallLineId.Sip) CallTransportType.SIP else CallTransportType.CELLULAR,
        lineId = lineId,
        lineLabel = "L",
        remoteNumber = "+15550100",
        remoteName = "Bob",
        direction = CallDirection.OUTGOING,
        timestampMs = 0L,
        durationSec = 0L,
    )

    // ------------------------------------------------------------- contacts

    @Test
    fun contactOptionsCarryVideoEnabledFromDescriptor() {
        val options = ContactCardPresentation.lineOptionsFor(
            lines(sips = listOf(sip(video = true), sip(id = "sip-2", video = false))),
        )
        val byId = options.filter { it.kind == ContactLineKind.SIP }.associateBy { it.lineId }
        assertTrue(byId.getValue(CallLineId.Sip("sip-1")).videoEnabled)
        assertFalse(byId.getValue(CallLineId.Sip("sip-2")).videoEnabled)
        // SIM options never carry video permission.
        assertTrue(options.filter { it.kind == ContactLineKind.SIM }.none { it.videoEnabled })
    }

    @Test
    fun contactSipOptionEligibilityMatrix() {
        val snapshot = lines(
            sips = listOf(
                sip(id = "sip-on", video = true),
                sip(id = "sip-off", registered = false, video = true),
                sip(id = "sip-novideo", video = false),
            ),
        )
        val options = ContactCardPresentation.lineOptionsFor(snapshot)
            .filter { it.kind == ContactLineKind.SIP }
            .associateBy { (it.lineId as CallLineId.Sip).accountId }

        val on = ContactCardPresentation.contactVideoEligibility(options.getValue("sip-on"), snapshot)
        assertEquals(VideoButtonState.VISIBLE, on.state)

        val off = ContactCardPresentation.contactVideoEligibility(options.getValue("sip-off"), snapshot)
        assertEquals(VideoButtonState.GREY, off.state)
        assertEquals(VideoButtonReason.OFFLINE, off.reason)

        val noVideo = ContactCardPresentation.contactVideoEligibility(options.getValue("sip-novideo"), snapshot)
        assertEquals(VideoButtonState.GREY, noVideo.state)
        assertEquals(VideoButtonReason.NOT_VIDEO_LINE, noVideo.reason)
    }

    @Test
    fun contactSimOptionNeverShowsVideoButton() {
        val snapshot = lines()
        val simOption = ContactCardPresentation.lineOptionsFor(snapshot)
            .single { it.kind == ContactLineKind.SIM }
        assertEquals(
            VideoButtonState.HIDDEN,
            ContactCardPresentation.contactVideoEligibility(simOption, snapshot).state,
        )
    }

    @Test
    fun contactNoVideoAccountHidesAllOptions() {
        val snapshot = lines(sips = listOf(sip(video = false)))
        val option = ContactCardPresentation.lineOptionsFor(snapshot)
            .single { it.kind == ContactLineKind.SIP }
        assertEquals(
            VideoButtonState.HIDDEN,
            ContactCardPresentation.contactVideoEligibility(option, snapshot).state,
        )
    }

    // -------------------------------------------------------------- recents

    @Test
    fun recentsSipRecordEligibilityFollowsItsAccount() {
        val snapshot = lines(
            sips = listOf(
                sip(id = "sip-on", video = true),
                sip(id = "sip-novideo", video = false),
                sip(id = "sip-off", registered = false, video = true),
            ),
        )
        val on = recentsVideoEligibility(record(CallLineId.Sip("sip-on")), snapshot)
        assertEquals(VideoButtonState.VISIBLE, on.state)

        val noVideo = recentsVideoEligibility(record(CallLineId.Sip("sip-novideo")), snapshot)
        assertEquals(VideoButtonState.GREY, noVideo.state)
        assertEquals(VideoButtonReason.NOT_VIDEO_LINE, noVideo.reason)

        val off = recentsVideoEligibility(record(CallLineId.Sip("sip-off")), snapshot)
        assertEquals(VideoButtonState.GREY, off.state)
        assertEquals(VideoButtonReason.OFFLINE, off.reason)
    }

    @Test
    fun recentsSimAndUnresolvedRecordsHideButton() {
        val snapshot = lines()
        assertEquals(
            VideoButtonState.HIDDEN,
            recentsVideoEligibility(record(simId), snapshot).state,
        )
        assertEquals(
            VideoButtonState.HIDDEN,
            recentsVideoEligibility(record(null), snapshot).state,
        )
        assertEquals(
            VideoButtonState.HIDDEN,
            recentsVideoEligibility(record(CallLineId.Sip("deleted-account")), snapshot).state,
        )
    }

    @Test
    fun recentsNoVideoAccountHidesButton() {
        val snapshot = lines(sips = listOf(sip(video = false)))
        assertEquals(
            VideoButtonState.HIDDEN,
            recentsVideoEligibility(record(CallLineId.Sip("sip-1")), snapshot).state,
        )
    }
}
