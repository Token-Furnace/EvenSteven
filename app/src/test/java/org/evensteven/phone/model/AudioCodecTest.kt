package org.evensteven.phone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioCodecTest {

    @Test
    fun serializeAndParseRoundTripPreservesOrderAndFlags() {
        val prefs = listOf(
            AudioCodecPreference("AMR-WB/16000/1", true),
            AudioCodecPreference("AMR/8000/1", true),
            AudioCodecPreference("OPUS/48000/2", true),
            AudioCodecPreference("PCMU/8000/1", false)
        )
        val raw = AudioCodecInfo.serializePreferences(prefs)
        val parsed = AudioCodecInfo.parsePreferences(raw)

        assertEquals(prefs, parsed)
        assertTrue(parsed[0].enabled)
        assertFalse(parsed[3].enabled)
    }

    @Test
    fun parseHandlesNullBlankAndMalformedEntries() {
        assertEquals(emptyList<AudioCodecPreference>(), AudioCodecInfo.parsePreferences(null))
        assertEquals(emptyList<AudioCodecPreference>(), AudioCodecInfo.parsePreferences("   "))
        val parsed = AudioCodecInfo.parsePreferences("badentry;amr/8000/1=1;=0;pcmu/8000/1=0")
        assertEquals(
            listOf(
                AudioCodecPreference("AMR/8000/1", true),
                AudioCodecPreference("PCMU/8000/1", false)
            ),
            parsed
        )
    }

    @Test
    fun pcmuAndPcmaAreMandatoryFallbackCodecs() {
        val pcmu = AudioCodecInfo("PCMU/8000/1", "PCMU", 8000, 1, true)
        val pcma = AudioCodecInfo("PCMA/8000/1", "PCMA", 8000, 1, true)
        val opus = AudioCodecInfo("OPUS/48000/2", "opus", 48000, 2, true)
        assertTrue(pcmu.isMandatoryFallback)
        assertTrue(pcma.isMandatoryFallback)
        assertFalse(opus.isMandatoryFallback)
    }
}
