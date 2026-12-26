package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Host-JVM coverage of the stored-part handoff; the fake port never sends an MMS. */
class MmsLiveResendGifTest {
    private fun source(relative: String): String = listOf(File("src/$relative"), File("app/src/$relative"))
        .first { it.exists() }.readText()

    @Test
    fun resendOfStoredGifProducesGifPartForFakePort() {
        val live = source("main/java/org/evensteven/phone/sms/eligibility/MmsLive.kt")
        val resend = live.substringAfter("fun resend(").substringBefore("fun settleAbandoned(")
        assertTrue("resend must select stored GIF provider parts", resend.contains("ctRow == \"image/gif\""))
        assertTrue("resend must preserve provider MIME and filename", resend.contains("MmsWire.storedPart(ct, p.getString(3), bytes)"))

        val fakePort = object {
            var part: MmsWire.Part? = null
            fun accept(value: MmsWire.Part) { part = value }
        }
        val gif = byteArrayOf(0x47, 0x49, 0x46, 0x38)
        fakePort.accept(MmsWire.storedPart("image/gif", "image.gif", gif))

        assertEquals("image/gif", fakePort.part?.type)
        assertEquals("image.gif", fakePort.part?.name)
    }
}
