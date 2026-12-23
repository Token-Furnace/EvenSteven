package org.evensteven.phone.ui.incall

import org.evensteven.phone.model.CallTransportType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #49 follow-up: the saveable pending-video request is the only thing that can
 * survive a non-rotation activity recreation while the CAMERA permission prompt
 * is up (the action itself is a lambda and cannot be saved). These pin the two
 * ways that could go wrong: a saver that does not round-trip, and a restored
 * request that fires on a call other than the one that asked for it.
 */
class InCallPendingVideoTest {

    @Test
    fun encodeDecodeRoundTripsEveryActionAndTransport() {
        for (transport in CallTransportType.entries) {
            for (action in PendingVideoAction.entries) {
                val request = PendingVideoRequest("call-$transport-$action", transport, action)
                assertEquals(request, PendingVideoRequest.decode(request.encode()))
            }
        }
    }

    @Test
    fun decodeDropsAbsentMalformedOrUnknownState() {
        assertNull(PendingVideoRequest.decode(null))
        assertNull(PendingVideoRequest.decode(emptyList()))
        assertNull(PendingVideoRequest.decode(listOf("call-1", "SIP")))
        assertNull(PendingVideoRequest.decode(listOf("call-1", "SIP", "TOGGLE_VIDEO", "extra")))
        assertNull(PendingVideoRequest.decode(listOf("call-1", "NOT_A_TRANSPORT", "TOGGLE_VIDEO")))
        assertNull(PendingVideoRequest.decode(listOf("call-1", "SIP", "NOT_AN_ACTION")))
    }

    @Test
    fun restoredActionOnlyRunsForTheCallItWasRequestedFor() {
        val request =
            PendingVideoRequest("call-1", CallTransportType.SIP, PendingVideoAction.TOGGLE_VIDEO)
        assertTrue(request.canRunFor("call-1", CallTransportType.SIP))
        assertFalse("a different call must never receive the action", request.canRunFor("call-2", CallTransportType.SIP))
        assertFalse("a different transport must never receive the action", request.canRunFor("call-1", CallTransportType.CELLULAR))
        assertFalse("no live call means no action", request.canRunFor(null, null))
        assertFalse("a blank call id is never current", request.canRunFor("", CallTransportType.SIP))
    }

    @Test
    fun deniedCameraAnswersWithAudioOnlyForTheRequestedAnswer() {
        for (action in PendingVideoAction.entries) {
            val request = PendingVideoRequest("call-1", CallTransportType.SIP, action)
            assertEquals(
                action == PendingVideoAction.ANSWER_WITH_VIDEO,
                request.answersWithAudioOnDenial("call-1", CallTransportType.SIP)
            )
            assertFalse(request.answersWithAudioOnDenial("call-2", CallTransportType.SIP))
            assertFalse(request.answersWithAudioOnDenial(null, null))
        }
    }
}
