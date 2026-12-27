package org.evensteven.phone.sip

import java.io.File
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #750: the Video switch must reach the incoming snapshot on a resync
 * without a new REGISTER. The engine needs a liblinphone Core, so the resync
 * verdict and snapshot run here and the store in syncAccounts is pinned from
 * source (precedent: CaptureProbeWiringTest).
 */
class LinphoneVideoSwitchResyncTest {

    private fun admit(video: Boolean): LinphoneAccountGate.Admitted {
        val account = SipAccount(
            id = "a1",
            displayName = "Test",
            username = "alice",
            password = "secret",
            domain = "example.org",
            videoEnabled = video,
        )
        return linphoneAccountGate(
            acc = account,
            route = SignalingRoute.resolve(account),
            admission = { SocksTurnRelayPolicy.Admission.Standard },
            pushContactParamsProvider = { null },
            embeddedTailscaleRelayProvider = { null },
            relayTokenProvider = null,
        ) as LinphoneAccountGate.Admitted
    }

    @Test
    fun switchChangeKeepsRegistrationAndReachesIncomingSnapshot() {
        for (on in listOf(true, false)) {
            val before = admit(on)
            val after = admit(!on)
            // Equal fields = syncAccounts keeps the registration.
            assertEquals(before.registrationFields, after.registrationFields)
            val snapshot = incomingAccountSnapshot(after.effectiveAccount, SipMediaEncryption.NONE)
            assertEquals(!on, snapshot.videoEnabled)
        }
    }

    @Test
    fun unchangedRegistrationStillStoresTheNewAccount() {
        val source = listOf(
            File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
            File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        ).first { it.exists() }.readText()
        val unchanged = source
            .substringAfter("if (registrationFields[acc.id] == verdict.registrationFields")
            .substringBefore("removeAccount(acc.id)")
        assertTrue(unchanged.contains("accountMeta[acc.id] = verdict.effectiveAccount"))
    }
}
