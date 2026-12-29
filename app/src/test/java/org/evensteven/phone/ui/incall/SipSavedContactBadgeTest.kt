package org.evensteven.phone.ui.incall

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.PeerIdentity
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.callPeer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * #37 saved-contact badge for internet calls: a SIP leg whose title comes
 * from the user's own saved contact must badge CONTACT ("Saved contact")
 * exactly like a cellular saved contact, while a caller-supplied SIP From
 * name without a saved contact stays fail-closed unbadged.
 */
class SipSavedContactBadgeTest {

    private fun sipCall(remoteName: String = "Teammate Zed", remoteNumber: String = "5550301") = UnifiedCallInfo(
        callId = "sip-1",
        transportType = CallTransportType.SIP,
        lineId = null,
        lineLabel = "SIP",
        remoteNumber = remoteNumber,
        remoteName = remoteName,
        isIncoming = true,
        phase = CallPhase.INCOMING,
        callerNameAllowsName = true
    )

    /** PeerIdentity.number is non-null exactly when the title came from a saved contact. */
    private fun savedContactPeer() = PeerIdentity.of("Teammate Zed", null, "5550301")

    @Test
    fun savedContactSipLegBadgesContactWhenNameAllowed() {
        assertEquals(
            CallerSourceBadge.CONTACT,
            InCallLogic.sipSavedContactBadge(sipCall(), savedContactPeer(), presentationAllowsName = true)
        )
    }

    @Test
    fun spoofedSentNameBesideSavedContactStillBadgesContactProvenance() {
        // Saved contact on top, caller-sent spoof name labelled below: the badge
        // decision must stay contact provenance, never the sender's. (The
        // labelled-below rendering itself is SentNameLine wiring, unchanged.)
        val peer = PeerIdentity.of("Teammate Zed", "Spook Zed", "5550301")
        assertEquals(
            CallerSourceBadge.CONTACT,
            InCallLogic.sipSavedContactBadge(sipCall(remoteName = "Spook Zed"), peer, presentationAllowsName = true)
        )
    }

    @Test
    fun savedContactSipLegStaysUnbadgedWhenNamePresentationDisallows() {
        assertNull(
            InCallLogic.sipSavedContactBadge(sipCall(), savedContactPeer(), presentationAllowsName = false)
        )
    }

    @Test
    fun callerSuppliedNameWithoutSavedContactNeverBadgesContact() {
        // SIP From display name only: fail closed, never presented as verified.
        // Built through callPeer so the guard pins the real fail-closed path.
        val peer = callPeer(null, "Sent Name Zed", "", "5550301", CallerNameSource.SIP_FROM)
        assertNull(
            InCallLogic.sipSavedContactBadge(
                sipCall(remoteName = "Sent Name Zed"),
                peer,
                presentationAllowsName = true
            )
        )
    }

    @Test
    fun bareNumberWithoutSavedContactNeverBadges() {
        val peer = callPeer(null, "5550301", "", "5550301", CallerNameSource.NUMBER)
        assertNull(
            InCallLogic.sipSavedContactBadge(
                sipCall(remoteName = "5550301", remoteNumber = "5550301"),
                peer,
                presentationAllowsName = true
            )
        )
    }

    @Test
    fun cellularLegNeverUsesTheSipFallback() {
        val cellular = sipCall().copy(transportType = CallTransportType.CELLULAR)
        assertNull(
            InCallLogic.sipSavedContactBadge(cellular, savedContactPeer(), presentationAllowsName = true)
        )
    }

    @Test
    fun nullCallOrNullPeerNeverBadges() {
        assertNull(InCallLogic.sipSavedContactBadge(null, savedContactPeer(), true))
        assertNull(InCallLogic.sipSavedContactBadge(sipCall(), null, true))
        assertNull(InCallLogic.sipSavedContactBadge(null, null, true))
    }

    @Test
    fun conferenceLegNeverBadgesSavedContact() {
        // A merged internet conference keeps its primary leg's source and the
        // saved-contact overlay, but the conference label names the call: the
        // saved-contact badge must not ride beside it (cellular conference
        // resolves CONFERENCE and badges nothing).
        val conference = sipCall(remoteName = "Teammate Zed").copy(isConference = true)
        assertNull(
            InCallLogic.sipSavedContactBadge(conference, savedContactPeer(), presentationAllowsName = true)
        )
    }

    @Test
    fun nonOverlaySourcesNeverBadgeEvenWhenNumberRidesBesideTheName() {
        // Latent fail-closed: a name whose provenance is not the saved-contact
        // overlay (built-in names resolve remoteName directly) must never badge
        // CONTACT even though PeerIdentity.number is non-null beside it.
        val builtIn = sipCall(remoteName = "Bank", remoteNumber = "611").copy(nameSource = CallerNameSource.BUILT_IN)
        val builtInPeer = PeerIdentity("Bank", null, "611")
        assertNull(
            InCallLogic.sipSavedContactBadge(builtIn, builtInPeer, presentationAllowsName = true)
        )
        val cached = sipCall(remoteName = "Cached Person").copy(nameSource = CallerNameSource.SYSTEM_CACHED)
        val cachedPeer = PeerIdentity("Cached Person", null, "5550301")
        assertNull(
            InCallLogic.sipSavedContactBadge(cached, cachedPeer, presentationAllowsName = true)
        )
    }
}
