package org.evensteven.phone.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SignalingEndpointHostTest {

    private data class HostCase(
        val input: String,
        val expectedHost: String?,
        val expectedTailscale: Boolean
    )

    private val cases = listOf(
        // IPv4 with explicit port.
        HostCase("100.75.1.2:5061", "100.75.1.2", true),
        HostCase("sip:100.88.12.34:5060", "100.88.12.34", true),
        // MagicDNS hostname with explicit port.
        HostCase("pbx.tail12345.ts.net:5061", "pbx.tail12345.ts.net", true),
        // Uppercase scheme and hostname.
        HostCase("SIPS:PBX.TAIL12345.TS.NET:5061", "PBX.TAIL12345.TS.NET", true),
        // Userinfo containing a colon password; separator is the last '@'.
        HostCase("sip:alice:secret@100.88.12.34:5060", "100.88.12.34", true),
        HostCase("sips:alice:p@ss@pbx.tail12345.ts.net:5061", "pbx.tail12345.ts.net", true),
        // Bracketed IPv6 with and without port.
        HostCase("[fd7a:115c:a1e0::1]", "fd7a:115c:a1e0::1", false),
        HostCase("[fd7a:115c:a1e0::1]:5061", "fd7a:115c:a1e0::1", false),
        HostCase("sip:alice@[2001:db8::10]:5060;transport=tcp", "2001:db8::10", false),
        // URI parameters and headers are stripped.
        HostCase("sip:100.88.12.34;transport=udp", "100.88.12.34", true),
        HostCase("100.88.12.34:5060;transport=udp?rport", "100.88.12.34", true),
        // Trailing dot is preserved by the parser and handled by classification.
        HostCase("PBX.TS.NET.", "PBX.TS.NET.", true),
        HostCase("pbx.tail12345.ts.net.:5061", "pbx.tail12345.ts.net.", true),
        // Pre-existing classifications remain unchanged.
        HostCase("pbx.tail12345.ts.net", "pbx.tail12345.ts.net", true),
        HostCase("PBX.TS.NET.", "PBX.TS.NET.", true),
        HostCase("sip:101@100.88.12.34:5060", "100.88.12.34", true),
        HostCase("100.75.1.2:5061", "100.75.1.2", true),
        HostCase(".ts.net", ".ts.net", false),
        HostCase("ts.net.evil.com", "ts.net.evil.com", false),
        HostCase("sip.zadarma.com", "sip.zadarma.com", false),
        // Empty, garbage, and malformed inputs yield null/false.
        HostCase("", null, false),
        HostCase("   ", null, false),
        HostCase("sip:", null, false),
        HostCase("SIPS:", null, false),
        HostCase("@", null, false),
        HostCase("sip:@", null, false),
        HostCase("[::1", null, false),
        HostCase("[::1]:5060", "::1", false),
        HostCase("[::1]junk", null, false),
        HostCase("[::1]:abc", null, false),
        HostCase("[]", null, false),
        HostCase("[::1]]", null, false),
        HostCase("::1", null, false),
        HostCase(":5060", null, false),
        HostCase(";transport=udp", null, false)
    )

    @Test
    fun extractHost_parsesSignalingEndpointsAcrossTable() {
        for (case in cases) {
            assertEquals(
                "extractHost(\"${case.input}\")",
                case.expectedHost,
                SignalingEndpointHost.extractHost(case.input)
            )
        }
    }

    @Test
    fun isTailscaleAddress_classifiesEndpointsAcrossTable() {
        for (case in cases) {
            val actual = TailscaleMonitor.isTailscaleAddress(case.input)
            if (case.expectedTailscale) {
                assertTrue("isTailscaleAddress(\"${case.input}\")", actual)
            } else {
                assertFalse("isTailscaleAddress(\"${case.input}\")", actual)
            }
        }
    }

    @Test
    fun bracketedIpv6WithPort_extractsFullInnerAddress() {
        assertEquals(
            "fd7a:115c:a1e0::1",
            SignalingEndpointHost.extractHost("sip:user:pass@[fd7a:115c:a1e0::1]:5061;transport=udp")
        )
        assertFalse(TailscaleMonitor.isTailscaleAddress("[::1]:5060"))
        assertFalse(TailscaleMonitor.isTailscaleAddress("[::1"))
    }
}
