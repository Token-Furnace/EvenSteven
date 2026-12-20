package org.evensteven.phone.sip

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #532/#49: the single audio-only-provider classifier lives in sip-api
 * so both engines and the app evaluate the same policy. These are the same
 * forms pinned by the app's SipCallTransitionsTest, asserted directly on the
 * shared implementation.
 */
class AudioOnlyProviderPolicyTest {

    @Test
    fun voipMsFormsAreAudioOnly() {
        assertTrue(AudioOnlyProviderPolicy.isAudioOnlyProviderDomain("voip.ms"))
        assertTrue(AudioOnlyProviderPolicy.isAudioOnlyProviderDomain("toronto3.voip.ms"))
        assertTrue(AudioOnlyProviderPolicy.isAudioOnlyProviderDomain("sip.voip.ms:5061"))
        assertTrue(AudioOnlyProviderPolicy.isAudioOnlyProviderDomain("sips://atlanta.voip.ms"))
        assertTrue(AudioOnlyProviderPolicy.isAudioOnlyProviderDomain("  TORONTO3.VOIP.MS "))
        assertTrue(AudioOnlyProviderPolicy.isAudioOnlyProviderDomain("https://voip.ms/path?q=1"))
    }

    @Test
    fun nonVoipMsFormsAreNotAudioOnly() {
        assertFalse(AudioOnlyProviderPolicy.isAudioOnlyProviderDomain("pbx.lab.example.net"))
        assertFalse(AudioOnlyProviderPolicy.isAudioOnlyProviderDomain("fakevoip.ms"))
        assertFalse(AudioOnlyProviderPolicy.isAudioOnlyProviderDomain("voip.ms.evil.example"))
        assertFalse(AudioOnlyProviderPolicy.isAudioOnlyProviderDomain(null))
        assertFalse(AudioOnlyProviderPolicy.isAudioOnlyProviderDomain(""))
        assertFalse(AudioOnlyProviderPolicy.isAudioOnlyProviderDomain("   "))
        assertFalse(AudioOnlyProviderPolicy.isAudioOnlyProviderDomain("[2001:db8::1]:5061"))
    }
}
