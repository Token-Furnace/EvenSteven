package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallNetworkSampleTest {

    @Test
    fun `wifi band derives from frequency`() {
        assertEquals("2.4GHz", CallNetworkSample.wifiBand(2437))
        assertEquals("5GHz", CallNetworkSample.wifiBand(5180))
        assertEquals("6GHz", CallNetworkSample.wifiBand(6105))
        assertEquals("unknown", CallNetworkSample.wifiBand(null))
        assertEquals("unknown", CallNetworkSample.wifiBand(900))
    }

    @Test
    fun `encode decode round trip keeps unknowns null never zero`() {
        val wifi = CallNetworkSample(
            transport = NetworkTransport.WIFI, vpn = false, validated = true, blocked = false,
            defaultNetworkChanges = 0, wifiDbm = -61, wifiFrequencyMhz = 5180,
            wifiTxLinkMbps = 866, wifiRxLinkMbps = 433,
        )
        assertEquals(wifi, CallNetworkSample.decode(wifi.encode()))

        val none = CallNetworkSample(transport = NetworkTransport.NONE)
        val decoded = CallNetworkSample.decode(none.encode())!!
        assertEquals(none, decoded)
        assertNull(decoded.validated)
        assertNull(decoded.wifiDbm)
        assertNull(decoded.cellularDbm)
        assertNull(decoded.cellularType)
    }

    @Test
    fun `blocked vpn cellular and frozen survive encoding`() {
        val s = CallNetworkSample(
            transport = NetworkTransport.CELLULAR, vpn = true, validated = false, blocked = true,
            defaultNetworkChanges = 2, cellularLevel = 2, cellularDbm = -104,
            cellularType = CellularType.LTE, frozen = true,
        )
        assertEquals(s, CallNetworkSample.decode(s.encode()))
    }

    @Test
    fun `garbage tokens do not decode to fabricated values`() {
        assertNull(CallNetworkSample.decode("garbage"))
        assertNull(CallNetworkSample.decode("W.1.2"))
        val unknownTransport = CallNetworkSample.decode("Z.0.-.0.0.-.-.-.-.-.-.-.0")
        assertNull(unknownTransport)
    }
}
