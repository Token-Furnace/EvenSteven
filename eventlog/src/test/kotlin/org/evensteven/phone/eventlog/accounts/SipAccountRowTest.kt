package org.evensteven.phone.eventlog.accounts

import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.ProviderPreset
import org.evensteven.phone.model.SignalingProxyType
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.TurnRelayTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host-JVM tests of the accounts row mapping (#851 step 3): field fidelity,
 * caller-ID normalization and the fail-closed policy-review rule. The
 * Room/SQLCipher round trip and Keystore quarantine need an Android runtime
 * (no Robolectric in this repo, phones off limits) and are OWED as
 * instrumentation, not faked here.
 */
class SipAccountRowTest {

    /** Every SipAccount field set away from its default, fixture values only. */
    private fun fullAccount() = SipAccount(
        id = "fixture-line-1",
        displayName = "Fixture Line",
        callerIdName = "  Fixture \"Name\"\u0007  ",
        username = "fixture-user",
        authUsername = "fixture-auth",
        password = "fixture-password",
        domain = "pbx.example.invalid",
        port = 5061,
        outboundProxy = "proxy.example.invalid",
        signalingProxyType = SignalingProxyType.SOCKS5,
        signalingProxyHost = "socks.example.invalid",
        signalingProxyPort = 1080,
        signalingProxyUsername = "fixture-socks-user",
        signalingProxyPassword = "fixture-socks-pass",
        signalingProxyAuthRequired = true,
        signalingProxyTls = true,
        mediaRelayPolicy = MediaRelayPolicy.RELAY_ONLY,
        turnRelayHost = "turn.example.invalid",
        turnRelayPort = 5349,
        turnRelayUsername = "fixture-turn-user",
        turnRelayPassword = "fixture-turn-pass",
        turnRelayRealm = "fixture-realm",
        turnRelayTransport = TurnRelayTransport.UDP,
        transport = SipTransport.TLS,
        preset = ProviderPreset.CUSTOM,
        enabled = true,
        videoEnabled = false,
        useEmbeddedTailscale = true,
        mediaEncryption = SipMediaEncryption.SRTP,
        mediaEncryptionMandatory = true,
        registerExpirySec = 300,
        keepAliveIntervalSec = 40,
        voicemailNumber = "*97",
    )

    @Test
    fun everyFieldRoundTrips() {
        val original = fullAccount()
        val reread = original.toRow().toAccount()
        assertEquals(original.copy(callerIdName = "Fixture Name"), reread)
        assertFalse(reread.requiresPolicyReview)
        assertTrue(reread.enabled)
    }

    @Test
    fun callerIdNameIsSanitizedAndCappedOnWrite() {
        val row = fullAccount().copy(callerIdName = "  Bad \"Name\"\u0007" + "x".repeat(40)).toRow()
        assertEquals(15, row.callerIdName.length)
        assertEquals("Bad Namexxxxxxx", row.callerIdName)
        // And again on read (defense in depth for a hand-edited DB).
        assertEquals("Bad Namexxxxxxx", row.copy(callerIdName = "  Bad \"Name\"\u0007" + "x".repeat(40)).toAccount().callerIdName)
    }

    @Test
    fun nullablePortsRoundTripBothWays() {
        val none = fullAccount().copy(signalingProxyPort = null, turnRelayPort = null)
        assertNull(none.toRow().toAccount().signalingProxyPort)
        assertNull(none.toRow().toAccount().turnRelayPort)
        val some = fullAccount()
        assertEquals(1080, some.toRow().toAccount().signalingProxyPort)
        assertEquals(5349, some.toRow().toAccount().turnRelayPort)
    }

    @Test
    fun unknownStoredEnumDisablesTheLineForReview() {
        val row = fullAccount().toRow()
        for (broken in listOf(
            row.copy(transport = "CARRIER_PIGEON"),
            row.copy(mediaEncryption = "ROT13"),
            row.copy(mediaRelayPolicy = "SOMETIMES"),
            row.copy(signalingProxyType = "QUIC_PROXY"),
            row.copy(turnRelayTransport = "TELEPORT"),
        )) {
            val account = broken.toAccount()
            assertTrue("unknown enum must require review", account.requiresPolicyReview)
            assertFalse("reviewed line must be disabled", account.enabled)
        }
    }

    @Test
    fun requiredEncryptionWithoutAModeRequiresReview() {
        val account = fullAccount().copy(
            mediaEncryption = SipMediaEncryption.NONE,
            mediaEncryptionMandatory = true,
        ).toRow().toAccount()
        assertTrue(account.requiresPolicyReview)
        assertFalse(account.enabled)
    }

    @Test
    fun explicitDisabledLineStaysDisabledWithoutReview() {
        val account = fullAccount().copy(enabled = false).toRow().toAccount()
        assertFalse(account.requiresPolicyReview)
        assertFalse(account.enabled)
    }

    @Test
    fun unknownPresetFallsBackToCustomWithoutReview() {
        val account = fullAccount().toRow().copy(preset = "GONE_PROVIDER").toAccount()
        assertEquals(ProviderPreset.CUSTOM, account.preset)
        assertFalse(account.requiresPolicyReview)
    }
}
