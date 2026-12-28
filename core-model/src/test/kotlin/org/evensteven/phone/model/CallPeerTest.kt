package org.evensteven.phone.model

import org.junit.Assert.assertEquals
import org.junit.Test

class CallPeerTest {
    private val number = "+15555550123"

    @Test
    fun savedContactTakesTheTitleAndTheSentNameIsKeptApart() {
        assertEquals(
            PeerIdentity("Test Person", "Other Name", number),
            callPeer("Test Person", "Other Name", "", number, CallerNameSource.SIP_FROM),
        )
    }

    @Test
    fun unsavedCallerShowsTheNumberNeverTheSentName() {
        assertEquals(
            PeerIdentity(number, "Other Name", null),
            callPeer(null, "Other Name", "", number, CallerNameSource.SIP_FROM),
        )
    }

    @Test
    fun simContactKeepsTheCarrierCallerId() {
        assertEquals(
            PeerIdentity("Test Person", "CARRIER NAME", number),
            callPeer(null, "Test Person", "CARRIER NAME", number, CallerNameSource.CONTACT),
        )
    }

    @Test
    fun aDialerLabelIsNotASentName() {
        assertEquals(
            PeerIdentity(number, null, null),
            callPeer(null, "Old Label", "", number, CallerNameSource.UNKNOWN),
        )
    }

    @Test
    fun hiddenNumberKeepsItsLabelAndConferenceKeepsItsName() {
        assertEquals(
            PeerIdentity("Private number", null, null),
            callPeer(null, "Private number", "", "", CallerNameSource.UNKNOWN),
        )
        assertEquals(
            PeerIdentity("Conference (2)", null, null),
            callPeer("Test Person", "Conference (2)", "", number, CallerNameSource.CONFERENCE),
        )
        assertEquals(
            PeerIdentity(null, "Other Name", null),
            callPeer(null, "Other Name", "", "", CallerNameSource.NETWORK),
        )
    }
}
