package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * #833 item 6: honest parse of an embedded RFC 3326 `Reason` header from an
 * engine's ended-reason text. linphone's ErrorInfo exposes none; the baresip
 * shim close text may embed one.
 */
class SipReasonHeaderTest {

    @Test
    fun absentWhenNoReasonHeader() {
        assertNull(parseReasonHeader("Call ended"))
        assertNull(parseReasonHeader("local hangup"))
        assertNull(parseReasonHeader("SIP 488 Not Acceptable Here"))
        assertNull(parseReasonHeader(""))
        assertNull(parseReasonHeader("   "))
    }

    @Test
    fun parsesProtocolCauseText() {
        val h = parseReasonHeader("Reason: SIP;cause=503;text=\"Service Unavailable\"")!!
        assertEquals("SIP", h.protocol)
        assertEquals(503, h.cause?.toInt())
        assertEquals("Service Unavailable", h.text)
    }

    @Test
    fun toleratesSpacesAroundParams() {
        val h = parseReasonHeader("Reason: SIP ;cause=503 ;text=\"x\"")!!
        assertEquals("SIP", h.protocol)
        assertEquals(503, h.cause?.toInt())
        assertEquals("x", h.text)
    }

    @Test
    fun keepsUnknownProtocolHonest() {
        val h = parseReasonHeader("Reason: Q.850;cause=16;text=\"Normal Call Clearing\"")!!
        assertEquals("Q.850", h.protocol)
        assertEquals(16, h.cause?.toInt())
        assertEquals("Normal Call Clearing", h.text)
    }

    @Test
    fun multipleReasonLinesTakesFirst() {
        val raw = "Reason: SIP;cause=408;text=\"Timeout\"\r\nReason: SIP;cause=500;text=\"Later\""
        val h = parseReasonHeader(raw)!!
        assertEquals(408, h.cause?.toInt())
        assertEquals("Timeout", h.text)
    }

    @Test
    fun missingCauseStaysNull() {
        val h = parseReasonHeader("Reason: SIP;text=\"no cause here\"")!!
        assertEquals("SIP", h.protocol)
        assertNull(h.cause)
        assertEquals("no cause here", h.text)
    }

    @Test
    fun nonNumericCauseStaysNull() {
        val h = parseReasonHeader("Reason: SIP;cause=abc;text=\"x\"")!!
        assertEquals("SIP", h.protocol)
        assertNull(h.cause)
    }

    @Test
    fun embeddedInsideMultilineCloseText() {
        val raw = "dialog closed\r\nReason: SIP;cause=486;text=\"Busy Here\"\r\nServer: x"
        val h = parseReasonHeader(raw)!!
        assertEquals(486, h.cause?.toInt())
        assertEquals("Busy Here", h.text)
    }

    @Test
    fun blankReasonHeaderIsAbsent() {
        assertNull(parseReasonHeader("Reason:"))
        assertNull(parseReasonHeader("Reason:   "))
    }

    @Test
    fun textParamOrderIndependent() {
        val h = parseReasonHeader("Reason: SIP;text=\"early\";cause=180")!!
        assertEquals(180, h.cause?.toInt())
        assertEquals("early", h.text)
    }
}
