package org.evensteven.phone.service

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SipForegroundServiceDnsMappingTest {

    @Test fun mapsHostAddresses() {
        val dns = listOf(
            InetAddress.getByName("192.0.2.1"),
            InetAddress.getByName("198.51.100.7"),
        )
        assertEquals(listOf("192.0.2.1", "198.51.100.7"), SipForegroundService.dnsServerStrings(dns))
    }

    @Test fun emptyListStaysEmpty() {
        assertEquals(emptyList<String>(), SipForegroundService.dnsServerStrings(emptyList()))
    }

    @Test fun ipv6HostAddressKept() {
        val dns = listOf(InetAddress.getByName("2001:db8::1"))
        val mapped = SipForegroundService.dnsServerStrings(dns)
        assertEquals(1, mapped.size)
        assertTrue(mapped.first().lowercase().contains("2001:db8"))
    }
}
