package org.evensteven.voicemail.omtp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class OmtpRequestBuilderTest {
    private fun builder(ct: String = "es", pv: String = "11", port: Int = 5499, prefix: String? = null) =
        OmtpRequestBuilder(ct, pv, port, prefix)

    @Test
    fun version11ActivateCarriesNoPort() {
        assertEquals("Activate:pv=11;ct=es", builder().buildActivateRequest())
    }

    @Test
    fun laterVersionsAddThePortAndPrefix() {
        assertEquals("Activate:pv=13;ct=es;pt=5499;//VVM", builder(pv = "13").buildActivateRequest())
        assertEquals("Activate:pv=12;ct=es;pt=0;//X", builder(pv = "12", port = 0, prefix = "//X").buildActivateRequest())
    }

    @Test
    fun deactivateHasTheSameFormInEveryVersion() {
        assertEquals("Deactivate:pv=11;ct=es", builder().buildDeactivateRequest())
        assertEquals("Deactivate:pv=13;ct=es", builder(pv = "13").buildDeactivateRequest())
    }

    @Test
    fun statusIsBareBeforeVersion13() {
        assertEquals("STATUS", builder().buildStatusRequest())
        assertEquals("STATUS", builder(pv = "12").buildStatusRequest())
        assertEquals("STATUS:pv=13;ct=es;pt=5499;//VVM", builder(pv = "13").buildStatusRequest())
    }

    @Test
    fun valuesThatCouldSmuggleAFieldAreRefused() {
        for (ct in listOf("a;b", "a=b", "a:b", "a\nb", "a\rb", "x".repeat(31))) {
            assertThrows(ct, IllegalArgumentException::class.java) { builder(ct = ct) }
        }
        for (pv in listOf("1", "09", "100", "1x", "")) {
            assertThrows(pv, IllegalArgumentException::class.java) { builder(pv = pv) }
        }
        for (port in listOf(-1, 17_000, 65_535)) {
            assertThrows("$port", IllegalArgumentException::class.java) { builder(port = port) }
        }
        for (prefix in listOf("a:b", "a;b", "x".repeat(31))) {
            assertThrows(prefix, IllegalArgumentException::class.java) { builder(prefix = prefix) }
        }
    }

    @Test
    fun theLimitsThemselvesAreAccepted() {
        builder(ct = "x".repeat(30), pv = "99", port = 16_999, prefix = "y".repeat(30))
        assertEquals("Activate:pv=11;ct=", builder(ct = "").buildActivateRequest())
    }
}
