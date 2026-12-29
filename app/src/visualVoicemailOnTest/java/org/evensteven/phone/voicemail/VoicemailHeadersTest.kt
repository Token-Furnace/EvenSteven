package org.evensteven.phone.voicemail

import java.time.Instant
import org.evensteven.voicemail.omtp.OmtpRequestBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoicemailHeadersTest {
    @Test
    fun internalDatesKeepTheirTimeZone() {
        val wanted = Instant.parse("2026-12-07T17:15:50Z").toEpochMilli()
        for (text in listOf(" 7-Dec-2026 13:15:50 -0400", "07-Dec-2026 17:15:50 +0000", "7-Dec-2026 22:45:50 +0530")) {
            assertEquals(text, wanted, parseInternalDate(text))
        }
    }

    @Test
    fun unreadableDatesGiveNull() {
        for (text in listOf("", "yesterday", "32-Dec-2026 10:00:00 +0000", "7-Dec-2026 10:00 +0000", "Sun, 27 Dec 2026 17:27:25 +0000")) {
            assertNull(text, parseInternalDate(text))
        }
    }

    @Test
    fun theCallerIsTheNumberBeforeTheAtSign() {
        for ((from, number) in listOf(
            "5555550123@vvm.example.net" to "5555550123",
            "<5555550123@vvm.example.net>" to "5555550123",
            "\"Some One\" <+15555550123@vvm.example.net>" to "+15555550123",
            "5555550123" to "5555550123",
        )) {
            assertEquals(from, number, callerNumber(from))
        }
    }

    @Test
    fun wordsGiveNoNumber() {
        for (from in listOf("", "<>", "Unknown@vvm.example.net", "private", "withheld <anonymous@x>", "555-0123@x", "@x")) {
            assertNull(from, callerNumber(from))
        }
    }

    @Test
    fun onlyTelusIsOfferedTheService() {
        assertNotNull(voicemailCarrierFor(1404))
        for (other in listOf(-1, 0, 1, 576, 1403, 1405, 1962)) assertNull("$other", voicemailCarrierFor(other))
    }

    @Test
    fun theTelusTextsNameThePortTheManifestListensOn() {
        val carrier = voicemailCarrierFor(1404)!!
        assertEquals("7723", carrier.activationNumber)
        assertEquals("Activate:pv=11;ct=;pt=5499;", carrier.activationText)
        assertEquals(OmtpRequestBuilder("", "11", 0, null).buildDeactivateRequest(), carrier.deactivationText)
        val manifest = java.io.File("src/visualVoicemailOn/AndroidManifest.xml").readText()
        assertTrue("android:port=\"5499\"" in manifest)
    }
}
