package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #750 Part B follow-up (G4): with the account Video switch off a later
 * update must never be accepted with video - the video stream is refused
 * (params video off) instead of deferring the offer onto a switch-off account
 * or accepting the update with video intact. Switch-on keeps defer+offer.
 *
 * LinphoneEngine cannot run on the host JVM; the wiring is pinned from source
 * (precedent: LinphoneAcceptUpdateContractTest).
 */
class LinphoneUpdatedByRemoteSwitchOffRefusalTest {

    private val source: String = listOf(
        File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
    ).first { it.exists() }.readText()

    private fun updatedWindow(): String {
        val start = source.indexOf("Call.State.UpdatedByRemote -> {")
        assertTrue("missing UpdatedByRemote branch", start >= 0)
        val end = source.indexOf("Call.State.Paused -> {", start)
        assertTrue("missing Paused anchor", end > start)
        return source.substring(start, end)
    }

    @Test
    fun switchOff_videoBearingUpdateRefusesTheVideoStream() {
        val window = updatedWindow()
        assertTrue(
            "switch off must refuse the video stream with params video off",
            window.contains("params.isVideoEnabled = false")
        )
        assertTrue(
            "the refused video stream must be Inactive",
            window.contains("params.videoDirection = MediaDirection.Inactive")
        )
        assertTrue(
            "the camera must not stay enabled through the refusal",
            window.contains("call.isCameraEnabled = false")
        )
    }

    @Test
    fun switchOff_refusalAnswersTheUpdate() {
        val window = updatedWindow()
        assertTrue(
            "the refusal must answer the pending update",
            window.contains("call.acceptUpdate(params)")
        )
    }

    @Test
    fun switchOn_videoAddStillDefersAndOffers() {
        val window = updatedWindow()
        assertTrue(
            "switch-on video add keeps the defer+offer",
            window.contains("runCatching { call.deferUpdate() }") &&
                window.contains("incomingVideoOffer = true")
        )
        assertTrue(
            "the defer branch must stay switch-on only",
            window.contains("!switchOff")
        )
    }

    @Test
    fun nonVideoUpdate_keepsThePlainAccept() {
        val window = updatedWindow()
        assertTrue(
            "non-video updates keep acceptUpdate(null)",
            window.contains("runCatching { call.acceptUpdate(null) }")
        )
    }
}
