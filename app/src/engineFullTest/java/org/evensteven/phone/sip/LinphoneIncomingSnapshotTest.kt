package org.evensteven.phone.sip

import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Issue #49: the Linphone INVITE snapshot construction is a pure helper so the
 * audio-only-provider verdict can be asserted without a liblinphone Core. The
 * verdict is evaluated from the captured account meta, never a later
 * repository read.
 */
class LinphoneIncomingSnapshotTest {

    private fun account(domain: String) = SipAccount(
        displayName = "Test",
        username = "alice",
        password = "secret",
        domain = domain,
    )

    @Test
    fun snapshotPinsAudioOnlyProviderVerdictFromMeta() {
        assertEquals(
            true,
            incomingAccountSnapshot(account("toronto3.voip.ms"), SipMediaEncryption.SRTP).audioOnlyProvider,
        )
        assertEquals(
            false,
            incomingAccountSnapshot(account("pbx.example.net"), SipMediaEncryption.SRTP).audioOnlyProvider,
        )
    }

    @Test
    fun snapshotCarriesIdentityPolicyAndEnabledPin() {
        val snapshot = incomingAccountSnapshot(account("voip.ms"), SipMediaEncryption.SRTP)
        assertEquals("Test", snapshot.lineLabel)
        assertEquals("UDP", snapshot.transportLabel)
        assertEquals(SipMediaEncryption.SRTP, snapshot.mediaEncryption)
        assertEquals(true, snapshot.enabledAtPin)
    }
}
