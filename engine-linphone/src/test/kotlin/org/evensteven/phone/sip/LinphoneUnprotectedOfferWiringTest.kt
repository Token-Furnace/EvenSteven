package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #50 wiring pins. The decision itself is tested in EncryptionGuardTest;
 * the liblinphone Core cannot be created in a host test, so these pins keep
 * the two places that stop plain RTP in front of the call.
 */
class LinphoneUnprotectedOfferWiringTest {

    private val source: String = listOf(
        File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
    ).first { it.exists() }.readText()

    private fun index(text: String, from: Int = 0): Int =
        source.indexOf(text, from).also { assertTrue("missing: $text", it >= 0) }

    @Test
    fun incomingOfferIsRefusedWith488BeforeThePhoneRings() {
        val refusal = index("EncryptionGuard.refusesOffer(requiredMode, offeredEncryption(call, requiredMode))")
        val decline = index("call.decline(Reason.NotAcceptable)", refusal)
        val stop = index("return", decline)
        val ring = index("listener.onIncomingCall(")
        assertTrue("the refusal must return before the call is announced", stop < ring)
    }

    @Test
    fun plainRetryIsSwitchedOffBeforeTheInviteIsSent() {
        val switch = index("\"sip\", \"retry_invite_after_offeranswer_failure\"")
        index(
            "if ((requiredMode != null || requiredByKey.isNotEmpty()) && !(emergencyDialing && emergencyAllowUnencrypted)) 0 else 1",
            switch
        )
        assertTrue(switch < index("core.inviteAddressWithParams(address, params)"))
    }
}
