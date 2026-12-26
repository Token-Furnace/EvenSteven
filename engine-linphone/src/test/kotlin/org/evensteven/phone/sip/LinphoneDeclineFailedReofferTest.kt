package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #750 Part B follow-up (G1): a failed refusal (acceptUpdate rc!=0 while
 * declining) cleared the upgrade banner/offer but left the remote re-INVITE
 * unanswered - the offer must be re-emitted (re-offer) so the UI/coordinator
 * retry can answer it instead of clearing the banner over an unanswered request.
 *
 * LinphoneEngine cannot run on the host JVM; the wiring is pinned from source
 * (precedent: LinphoneAcceptUpdateContractTest).
 */
class LinphoneDeclineFailedReofferTest {

    private val source: String = listOf(
        File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
    ).first { it.exists() }.readText()

    private fun respondWindow(): String {
        val start = source.indexOf("override fun respondToRemoteVideoUpgrade(key: String, accept: Boolean)")
        assertTrue("missing respondToRemoteVideoUpgrade", start >= 0)
        val end = source.indexOf("override fun switchCamera()", start)
        assertTrue("missing switchCamera anchor", end > start)
        return source.substring(start, end)
    }

    @Test
    fun failedDecline_reoffersTheOfferInsteadOfClearingIt() {
        val window = respondWindow()
        assertTrue(
            "a failed decline must re-emit the offer (re-offer), not clear it",
            window.contains("incomingVideoOffer = acceptRc != 0 && !accept")
        )
    }

    @Test
    fun failedAccept_stillClearsTheOfferWithTheRejectionSurfaced() {
        val window = respondWindow()
        assertTrue(
            "the accept-failure rejection surface must stay",
            window.contains("listener.onSipVideoUpgradeRejected(key, \"video upgrade could not be sent\")") &&
                window.contains("if (accept)")
        )
        assertTrue(
            "the success path keeps clearing the offer",
            window.contains("emitVideoState(key, call, incomingVideoOffer = false)")
        )
    }

    @Test
    fun failedDecline_keepsTheFailureLogAndNeverClaimsSuccess() {
        val window = respondWindow()
        assertTrue(
            "the failed log with rc must stay",
            window.contains("failed rc=\$acceptRc")
        )
        assertFalse(
            "a failed decline must not log the success shape",
            window.contains("Remote video upgrade declined\"")
        )
    }
}
