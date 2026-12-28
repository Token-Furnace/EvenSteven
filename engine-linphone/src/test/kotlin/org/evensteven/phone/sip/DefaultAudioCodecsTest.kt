package org.evensteven.phone.sip

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultAudioCodecsTest {

    @Test
    fun codecsThatProvidersRequireAreOnInAFreshInstall() {
        // #1202: a line limited to one of these answered 488 with default settings.
        listOf("G722", "GSM", "G729", "g729", "AMR", "AMR-WB").forEach {
            assertTrue(it, DefaultAudioCodecs.turnOn(it))
        }
    }

    @Test
    fun otherCodecsKeepTheSdkDefault() {
        listOf("iLBC", "iSAC", "BV16", "L16", "speex", "opus", "PCMU", "telephone-event").forEach {
            assertFalse(it, DefaultAudioCodecs.turnOn(it))
        }
    }
}
