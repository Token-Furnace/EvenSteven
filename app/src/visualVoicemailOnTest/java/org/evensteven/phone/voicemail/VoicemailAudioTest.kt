package org.evensteven.phone.voicemail

import org.junit.Assert.assertEquals
import org.junit.Test

class VoicemailAudioTest {
    private fun speech(level: Double) = List(50) { if (it % 3 == 0) level / 10 else level }

    @Test
    fun aQuietCallerIsRaisedToTheUsualLevel() {
        assertEquals(10.0, VoicemailAudio.quietGain(speech(0.005)), 0.001)
        assertEquals(1.0, VoicemailAudio.quietGain(speech(0.2)), 0.0)
    }

    @Test
    fun theLeadOfSilenceDoesNotCount() =
        assertEquals(10.0, VoicemailAudio.quietGain(List(200) { 0.0 } + speech(0.005)), 0.001)

    @Test
    fun evenNoiseAndSilenceStayAsTheyAre() {
        assertEquals(1.0, VoicemailAudio.quietGain(List(50) { 0.004 + it % 2 * 0.001 }), 0.0)
        assertEquals(1.0, VoicemailAudio.quietGain(List(50) { 0.0 }), 0.0)
        assertEquals(1.0, VoicemailAudio.quietGain(emptyList()), 0.0)
    }

    @Test
    fun thereIsALimit() = assertEquals(30.0, VoicemailAudio.quietGain(speech(0.0001)), 0.0)
}
