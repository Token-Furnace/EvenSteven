package org.evensteven.phone.model

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Issue #1374: the default transport for a NEW SIP account is decided by the
 * account domain. sip2sip.info (case-insensitive, surrounding whitespace
 * ignored, optional trailing dot; subdomains are the same domain) defaults to
 * TLS; every other domain keeps UDP. Existing accounts and provider presets
 * are untouched.
 */
class SipNewAccountTransportTest {

    @Test
    fun sip2sipInfoVariantsDefaultToTls() {
        val cases =
            listOf(
                "sip2sip.info",
                "SIP2SIP.INFO",
                " sip2sip.info ",
                "sip2sip.info.",
                "  SIP2SIP.INFO.  ",
                "Sip2Sip.Info",
                "\tsip2sip.info\n"
            )
        cases.forEach { domain ->
            assertEquals(
                "domain [$domain] must default to TLS",
                SipTransport.TLS,
                defaultTransportForNewAccountDomain(domain)
            )
        }
    }

    @Test
    fun otherDomainsAndBlankKeepUdp() {
        val cases =
            listOf(
                "example.com",
                "example.com.",
                " sip.example.com ",
                "SIP2SIP.INFO.EVIL.COM",
                "sip2sip.info.evil.com",
                "sip2sipinfo",
                "sip2sip.infoo",
                "",
                "   "
            )
        cases.forEach { domain ->
            assertEquals(
                "domain [$domain] must keep UDP",
                SipTransport.UDP,
                defaultTransportForNewAccountDomain(domain)
            )
        }
        assertEquals(SipTransport.UDP, defaultTransportForNewAccountDomain(null))
    }

    @Test
    fun subdomainsOfSip2sipInfoAreTheSameDomain() {
        val cases =
            listOf(
                "sip.sip2sip.info",
                "proxy.sip2sip.info.",
                " SIP.SIP2SIP.INFO ",
                "a.b.sip2sip.info"
            )
        cases.forEach { domain ->
            assertEquals(
                "subdomain [$domain] is the same domain and must default to TLS",
                SipTransport.TLS,
                defaultTransportForNewAccountDomain(domain)
            )
        }
    }

    @Test
    fun providerPresetsKeepTheirDefaultTransports() {
        val expected =
            mapOf(
                ProviderPreset.LOCAL_PBX to SipTransport.UDP,
                ProviderPreset.TAILSCALE_PBX to SipTransport.UDP,
                ProviderPreset.Q_PBX to SipTransport.TLS,
                ProviderPreset.LINPHONE to SipTransport.TLS,
                ProviderPreset.VOIP_MS to SipTransport.TLS,
                ProviderPreset.TELNYX to SipTransport.TLS,
                ProviderPreset.TWILIO to SipTransport.TLS,
                ProviderPreset.ONSIP to SipTransport.TLS,
                ProviderPreset.CALLCENTRIC to SipTransport.UDP,
                ProviderPreset.SIPGATE to SipTransport.UDP,
                ProviderPreset.FRITZBOX to SipTransport.UDP,
                ProviderPreset.OVH_TELECOM to SipTransport.UDP,
                ProviderPreset.ZADARMA to SipTransport.UDP,
                ProviderPreset.SIPNET to SipTransport.UDP,
                ProviderPreset.MANGO_OFFICE to SipTransport.UDP,
                ProviderPreset.BRASTEL to SipTransport.UDP,
                ProviderPreset.CUSTOM to SipTransport.UDP
            )
        assertEquals(17, ProviderPreset.entries.size)
        ProviderPreset.entries.forEach { preset ->
            assertEquals(
                "preset ${preset.name} must keep its defaultTransport",
                expected[preset],
                preset.defaultTransport
            )
        }
    }

    @Test
    fun sipAccountDataClassDefaultTransportStaysUdp() {
        // Issue #1374 keeps SipAccount's own default UDP so existing call
        // sites and serialization do not shift; only the new-account editor
        // default changes.
        val account =
            SipAccount(
                displayName = "Alice",
                username = "alice",
                password = "p",
                domain = "example.com"
            )
        assertEquals(SipTransport.UDP, account.transport)
        assertEquals(SipTransport.UDP, SipAccount(displayName = "", username = "", password = "", domain = "").transport)
    }
}
