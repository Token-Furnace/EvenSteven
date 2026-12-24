package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelSafeMtuTest {
    /** Mediastreamer keeps 60 bytes of the MTU free, then adds the RTP header and the SRTP tag. */
    @Test
    fun fullVideoPacketFitsTheTunnelWithoutSplitting() {
        val payload = TUNNEL_SAFE_MTU - 60
        val rtpHeader = 12
        val srtpTag = 10
        val ipv4AndUdpHeaders = 28
        assertTrue(payload + rtpHeader + srtpTag + ipv4AndUdpHeaders <= 1280)
    }

    @Test
    fun engineSetsTheLimit() {
        val source = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()
        assertTrue(source.contains("core.setMtu(TUNNEL_SAFE_MTU)"))
    }
}
