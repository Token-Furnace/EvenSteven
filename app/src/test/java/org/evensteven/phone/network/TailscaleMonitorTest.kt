package org.evensteven.phone.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TailscaleMonitorTest {

    @Test
    fun tailscaleIpv4_strictlyMatchesRfc6598Range() {
        // Valid 100.64.0.0/10 addresses
        assertTrue(TailscaleMonitor.isTailscaleIpv4("100.64.0.1"))
        assertTrue(TailscaleMonitor.isTailscaleIpv4("100.100.100.100"))
        assertTrue(TailscaleMonitor.isTailscaleIpv4("100.127.255.254"))

        // Out-of-range boundaries
        assertFalse(TailscaleMonitor.isTailscaleIpv4("100.63.255.255"))
        assertFalse(TailscaleMonitor.isTailscaleIpv4("100.128.0.0"))
        assertFalse(TailscaleMonitor.isTailscaleIpv4("192.168.1.10"))
        assertFalse(TailscaleMonitor.isTailscaleIpv4("10.0.0.1"))
        assertFalse(TailscaleMonitor.isTailscaleIpv4("100.64.0.256"))
        assertFalse(TailscaleMonitor.isTailscaleIpv4("not.an.ip.addr"))
    }

    @Test
    fun tailscaleAddress_detectsMagicDnsAndSipUrisSafely() {
        assertTrue(TailscaleMonitor.isTailscaleAddress("pbx.tail12345.ts.net"))
        assertTrue(TailscaleMonitor.isTailscaleAddress("PBX.TS.NET."))
        assertTrue(TailscaleMonitor.isTailscaleAddress("sip:101@100.88.12.34:5060"))
        assertTrue(TailscaleMonitor.isTailscaleAddress("100.75.1.2:5061"))

        assertFalse(TailscaleMonitor.isTailscaleAddress(".ts.net"))
        assertFalse(TailscaleMonitor.isTailscaleAddress("ts.net.evil.com"))
        assertFalse(TailscaleMonitor.isTailscaleAddress("sip.zadarma.com"))
        assertFalse(TailscaleMonitor.isTailscaleAddress(""))
    }
}
