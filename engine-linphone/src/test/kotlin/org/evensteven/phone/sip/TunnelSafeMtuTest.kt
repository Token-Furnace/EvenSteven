package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelSafeMtuTest {
    /**
     * Worst modelled mediastreamer sizing: payload budget = MTU - 40
     * (IPv4+UDP+RTP reserved), SRTP tag appended after sizing. The full
     * on-wire IPv4 packet must fit the 1280-byte tunnel even with a 12-byte
     * RTP header extension and a 16-byte AES-GCM tag, with margin to spare
     * in the baseline (HMAC-SHA1-80, no extension) case.
     */
    @Test
    fun fullVideoPacketFitsTheTunnelWithoutSplitting() {
        val mediaPayload = TUNNEL_SAFE_MTU - 40
        val rtpHeader = 12
        val ipv4AndUdpHeaders = 28
        for (srtpTag in listOf(10, 16)) {
            for (rtpExtension in listOf(0, 12)) {
                val wire = mediaPayload + rtpHeader + rtpExtension + srtpTag + ipv4AndUdpHeaders
                assertTrue("wire=$wire tag=$srtpTag ext=$rtpExtension", wire <= 1280)
            }
        }
        val baselineWire = mediaPayload + rtpHeader + 10 + ipv4AndUdpHeaders
        assertTrue("baseline wire=$baselineWire", baselineWire <= 1280 - 20)
    }

    @Test
    fun engineSetsTheLimit() {
        val source = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()
        assertTrue(source.contains("core.setMtu(TUNNEL_SAFE_MTU)"))
    }
}
