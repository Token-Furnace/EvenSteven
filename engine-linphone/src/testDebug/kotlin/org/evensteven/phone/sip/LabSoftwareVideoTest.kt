package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Test

class LabSoftwareVideoTest {
    @Test
    fun onlyEmulatorsGetSoftwareVideoAndTheSwitchTurnsItOff() {
        assertEquals(setOf("H264"), LabSoftwareVideo.codecs("ranchu", ""))
        assertEquals(setOf("H264"), LabSoftwareVideo.codecs("goldfish", ""))
        assertEquals(emptySet<String>(), LabSoftwareVideo.codecs("qcom", ""))
        assertEquals(emptySet<String>(), LabSoftwareVideo.codecs("exynos2100", "h264"))
        assertEquals(emptySet<String>(), LabSoftwareVideo.codecs("ranchu", "off"))
    }
}
