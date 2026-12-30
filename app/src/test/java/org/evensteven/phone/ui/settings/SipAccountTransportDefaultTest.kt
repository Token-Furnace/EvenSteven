package org.evensteven.phone.ui.settings

import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipTransport
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Issue #1374 editor-facing rule: typing the domain of a NEW account
 * (existing == null) defaults the transport by domain (sip2sip.info -> TLS)
 * while the user has not picked a transport themselves; an explicit pick
 * keeps their choice on later keystrokes, and existing accounts keep their
 * stored transport untouched.
 */
class SipAccountTransportDefaultTest {

    private val existing =
        SipAccount(
            displayName = "Alice",
            username = "alice",
            password = "p",
            domain = "sip2sip.info",
            transport = SipTransport.UDP
        )

    @Test
    fun savingLoginRemovesServerSpacesAndPreservesCredentials() {
        val saved = existing.withSipLogin(" Ab C ", " Pa ssWord ", " sip2 sip. info ")
        assertEquals("sip2sip.info", saved.domain)
        assertEquals(" Ab C ", saved.username)
        assertEquals(" Pa ssWord ", saved.password)
        assertEquals(saved, saved.withSipLogin(saved.username, saved.password, saved.domain))
        assertEquals(existing, existing.withSipLogin(existing.username, existing.password, existing.domain))
    }

    @Test
    fun wrapperPinsDomainDefaults() {
        assertEquals(SipTransport.TLS, defaultTransportForNewAccountDomain("sip2sip.info"))
        assertEquals(SipTransport.TLS, defaultTransportForNewAccountDomain("SIP2SIP.INFO"))
        assertEquals(SipTransport.TLS, defaultTransportForNewAccountDomain(" sip2sip.info "))
        assertEquals(SipTransport.TLS, defaultTransportForNewAccountDomain("sip2sip.info."))
        assertEquals(SipTransport.UDP, defaultTransportForNewAccountDomain("example.com"))
        assertEquals(SipTransport.UDP, defaultTransportForNewAccountDomain(""))
    }

    @Test
    fun newUntouchedAccountFollowsDomainWhileTyping() {
        assertEquals(
            SipTransport.TLS,
            transportAfterDomainTyping(null, "sip2sip.info", false, SipTransport.UDP)
        )
        assertEquals(
            SipTransport.TLS,
            transportAfterDomainTyping(null, "SIP2SIP.INFO.", false, SipTransport.UDP)
        )
        assertEquals(
            SipTransport.UDP,
            transportAfterDomainTyping(null, "example.com", false, SipTransport.UDP)
        )
        assertEquals(
            SipTransport.UDP,
            transportAfterDomainTyping(null, "", false, SipTransport.UDP)
        )
    }

    @Test
    fun explicitTransportPickKeepsChoiceOnLaterKeystrokes() {
        assertEquals(
            SipTransport.UDP,
            transportAfterDomainTyping(null, "sip2sip.info", true, SipTransport.UDP)
        )
        assertEquals(
            SipTransport.TCP,
            transportAfterDomainTyping(null, "sip2sip.info", true, SipTransport.TCP)
        )
        assertEquals(
            SipTransport.TLS,
            transportAfterDomainTyping(null, "example.com", true, SipTransport.TLS)
        )
    }

    @Test
    fun existingAccountKeepsStoredTransportUntouched() {
        assertEquals(
            SipTransport.UDP,
            transportAfterDomainTyping(existing, "sip2sip.info", false, SipTransport.UDP)
        )
        assertEquals(
            SipTransport.TCP,
            transportAfterDomainTyping(existing, "sip2sip.info", true, SipTransport.TCP)
        )
        assertEquals(
            null,
            transportAfterDomainTyping(existing, "sip2sip.info", false, null)
        )
    }

    @Test
    fun domainTypingPortFollowsTransportChange() {
        // UDP -> TLS while typing sip2sip.info: default port 5060 -> 5061.
        assertEquals("5061", portAfterDomainTyping("5060", SipTransport.UDP, SipTransport.TLS))
        // TLS -> UDP typing away from sip2sip.info: 5061 -> 5060.
        assertEquals("5060", portAfterDomainTyping("5061", SipTransport.TLS, SipTransport.UDP))
    }

    @Test
    fun customPortTextKeptVerbatim() {
        assertEquals("5070", portAfterDomainTyping("5070", SipTransport.UDP, SipTransport.TLS))
        assertEquals("", portAfterDomainTyping("", SipTransport.UDP, SipTransport.TLS))
        assertEquals("99999", portAfterDomainTyping("99999", SipTransport.TLS, SipTransport.UDP))
    }

    @Test
    fun noTransportChangeKeepsPortText() {
        assertEquals("5060", portAfterDomainTyping("5060", SipTransport.UDP, SipTransport.UDP))
        assertEquals("5061", portAfterDomainTyping("5061", SipTransport.TLS, SipTransport.TLS))
        // No transport change (explicit pick / existing account / same-domain
        // keystroke): the port text is returned untouched.
        assertEquals("5070", portAfterDomainTyping("5070", SipTransport.UDP, SipTransport.UDP))
        // previousTransport == null: no port switch either.
        assertEquals("5060", portAfterDomainTyping("5060", null, SipTransport.TLS))
    }

    @Test
    fun newUntouchedSip2sipKeystrokeDefaultsTlsAndPort5061() {
        val r = domainTypingResult(null, "sip2sip.info", false, SipTransport.UDP, "5060")
        assertEquals(SipTransport.TLS, r.transport)
        assertEquals("5061", r.portText)
    }

    @Test
    fun customPort5070PreservedOnDomainDefault() {
        val r = domainTypingResult(null, "sip2sip.info", false, SipTransport.UDP, "5070")
        assertEquals(SipTransport.TLS, r.transport)
        assertEquals("5070", r.portText)
        val blank = domainTypingResult(null, "sip2sip.info", false, SipTransport.UDP, "")
        assertEquals(SipTransport.TLS, blank.transport)
        assertEquals("", blank.portText)
    }

    @Test
    fun explicitPickKeepsTransportAndPort() {
        val udp = domainTypingResult(null, "sip2sip.info", true, SipTransport.UDP, "5060")
        assertEquals(SipTransport.UDP, udp.transport)
        assertEquals("5060", udp.portText)
        val tcp = domainTypingResult(null, "sip2sip.info", true, SipTransport.TCP, "5060")
        assertEquals(SipTransport.TCP, tcp.transport)
        assertEquals("5060", tcp.portText)
    }

    @Test
    fun existingAccountUntouchedIncludingPort() {
        val r = domainTypingResult(existing, "sip2sip.info", false, SipTransport.UDP, "5060")
        assertEquals(SipTransport.UDP, r.transport)
        assertEquals("5060", r.portText)
        val reviewNull = domainTypingResult(existing, "sip2sip.info", false, null, "5060")
        assertEquals(null, reviewNull.transport)
        assertEquals("5060", reviewNull.portText)
    }

    @Test
    fun typingAwayFromSip2sipSwitchesPortBack() {
        val r = domainTypingResult(null, "example.com", false, SipTransport.TLS, "5061")
        assertEquals(SipTransport.UDP, r.transport)
        assertEquals("5060", r.portText)
    }
}
