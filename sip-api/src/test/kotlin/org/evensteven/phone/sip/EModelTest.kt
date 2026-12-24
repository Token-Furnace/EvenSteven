package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EModelTest {
    private fun est(
        codec: String,
        payloadKbps: Float? = null,
        loss: Float = 0f,
        delayMs: Float? = 0f,
    ) = EModel.estimate(codec, payloadKbps, loss, delayMs)

    @Test
    fun `clean G711 is about 3_25`() {
        val score = est("PCMU")!!
        // Hand check (G.107.2): R = 148 - 54.8 = 93.2, Rx = 63.0, MOS = 3.254
        assertEquals(3.25f, score, 0.05f)
    }

    @Test
    fun `opus 48 clean is 4_5`() {
        val score = est("opus", payloadKbps = 48f)!!
        assertEquals(4.5f, score, 0.001f)
    }

    @Test
    fun `more loss or delay never raises the score`() {
        val clean = est("opus", payloadKbps = 32f, delayMs = 50f)!!
        val loss = est("opus", payloadKbps = 32f, loss = 5f, delayMs = 50f)!!
        val delay = est("opus", payloadKbps = 32f, delayMs = 300f)!!
        val both = est("opus", payloadKbps = 32f, loss = 5f, delayMs = 300f)!!
        assertTrue(loss <= clean)
        assertTrue(delay <= clean)
        assertTrue(both <= loss)
        assertTrue(both <= delay)
    }

    @Test
    fun `delay 100 ms costs nothing`() {
        val at100 = est("PCMA", delayMs = 100f)!!
        val atZero = est("PCMA", delayMs = 0f)!!
        assertEquals(atZero, at100, 0.0001f)
    }

    @Test
    fun `unknown codec is null`() {
        assertNull(est("ISAC"))
        assertNull(est("AMR-WB"))
        assertNull(est(""))
    }

    @Test
    fun `opus under 13 or unknown bit rate is null`() {
        assertNull(est("opus", payloadKbps = null))
        assertNull(est("opus", payloadKbps = 12f))
        // 13 is the lowest published point: valid.
        assertTrue(est("opus", payloadKbps = 13f) != null)
    }

    @Test
    fun `codec names compare without case`() {
        assertEquals(est("pcmu"), est("PCMU"))
        assertEquals(est("OpUs", payloadKbps = 24f), est("opus", payloadKbps = 24f))
    }

    @Test
    fun `null delay leaves delay out`() {
        val noDelay = est("G722", delayMs = null)!!
        val zero = est("G722", delayMs = 0f)!!
        assertEquals(zero, noDelay, 0.0001f)
    }

    @Test
    fun `score never below 1`() {
        val awful = est("G729", loss = 100f, delayMs = 2000f)!!
        assertTrue(awful >= 1.0f)
        assertEquals(1.0f, awful, 0.0001f)
    }

    @Test
    fun `g722 clean is better than g711`() {
        assertTrue(est("G722")!! > est("PCMU")!!)
    }
}
