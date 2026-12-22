package org.evensteven.phone.sip

import org.evensteven.phone.lab.labAudioSdkDiagLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LabAudioSdkDiagLineTest {
    @Test
    fun keepsPlayerAndGainLinesWithoutThePath() {
        assertEquals(
            "MSFilePlayer[0x7a]: tone.wav opened: rate=8000,channel=1, length=5000 ms",
            labAudioSdkDiagLine(
                "MSFilePlayer[0x7a]: /data/user/0/app/files/tone.wav opened: rate=8000,channel=1, length=5000 ms"
            ),
        )
        val gain = "MSVolume[0x7b]: set gain to [0.000000 db], [1.000000] linear"
        assertEquals(gain, labAudioSdkDiagLine(gain))
    }

    @Test
    fun dropsOtherLinesAndAnythingWithAnAddress() {
        assertNull(labAudioSdkDiagLine("channel [0x1]: message sent"))
        assertNull(labAudioSdkDiagLine("MSVolume sip:alice"))
        assertNull(labAudioSdkDiagLine("MSVolume alice@example.org"))
        assertNull(labAudioSdkDiagLine("MSFilePlayer 192.0.2.10"))
    }
}
