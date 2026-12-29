package org.evensteven.voicemail.omtp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class CarrierTextTest {
    @Test
    fun readsEventAndFields() {
        val text = parseCarrierText("//VVM:STATUS:st=R;rc=0;pw=a=b;;junk;=x")!!
        assertEquals("STATUS", text.event)
        assertEquals(mapOf("st" to "R", "rc" to "0", "pw" to "a=b"), text.fields)
        assertFalse(text.toString().contains("a=b"))
        assertEquals("MBU", parseCarrierText("//VVM:SYNC:ev=MBU")!!.fields["ev"])
    }

    @Test
    fun otherTextsAreNotVoicemailTexts() {
        for (body in listOf("", "//VVM", "//VVM:", "//VVM:STATUS", "//VVM::st=R", "STATUS:st=R", "hello //VVM:STATUS:st=R")) {
            assertNull(body, parseCarrierText(body))
        }
    }
}
