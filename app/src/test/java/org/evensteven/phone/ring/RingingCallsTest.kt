package org.evensteven.phone.ring

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RingingCallsTest {
    private val ringing = RingingCalls()

    private fun sip(owner: String = "sip1", hasAlert: Boolean = true) =
        RingingCall(owner, RingTransport.SIP, "sip:a", "SIP", hasAlert)

    private fun sim(owner: String = "sim1", hasAlert: Boolean = true, rungByTelecom: Boolean = false) =
        RingingCall(owner, RingTransport.CELLULAR, "sim:1", "SIM", hasAlert, rungByTelecom)

    @Test
    fun `the newest call is heard and the older one again after it`() {
        ringing.add(sip())
        assertTrue(ringing.anotherRings(RingTransport.CELLULAR))
        ringing.add(sim())
        assertEquals("sim1", ringing.heard?.owner)
        ringing.remove("sim1")
        assertEquals("sip1", ringing.heard?.owner)
        ringing.remove("sip1")
        assertNull(ringing.heard)
        assertTrue(ringing.isEmpty())
    }

    @Test
    fun `the end of the older call does not touch the newer one`() {
        ringing.add(sip())
        ringing.add(sim())
        ringing.remove("sip1")
        assertEquals("sim1", ringing.heard?.owner)
    }

    @Test
    fun `a silent line does not silence the other call`() {
        ringing.add(sip())
        ringing.add(sim(hasAlert = false))
        assertEquals("sip1", ringing.heard?.owner)
    }

    @Test
    fun `declining one call leaves the other ringing`() {
        ringing.add(sip())
        ringing.add(sim())
        ringing.silence("sim1")
        assertEquals("sip1", ringing.heard?.owner)
    }

    @Test
    fun `silencing means every ringing call and lasts`() {
        ringing.add(sip())
        ringing.add(sim())
        ringing.silenceAll()
        assertNull(ringing.heard)
        ringing.add(sim())
        assertNull(ringing.heard)
        ringing.add(sim("sim2"))
        assertEquals("a new call rings", "sim2", ringing.heard?.owner)
    }

    @Test
    fun `the app rings on for a SIM call after Telecom was told to stop`() {
        ringing.add(sim(rungByTelecom = true))
        ringing.add(sip())
        assertTrue(ringing.rungByTelecom)
        ringing.takeOverFromTelecom()
        ringing.remove("sip1")
        assertEquals("sim1", ringing.heard?.owner)
        assertFalse(ringing.rungByTelecom)
    }

    @Test
    fun `one call per transport`() {
        ringing.add(sip())
        ringing.add(sip("sip2"))
        assertFalse(ringing.has("sip1"))
        assertFalse(ringing.anotherRings(RingTransport.SIP))
    }

    @Test
    fun `a call silenced by screening still counts as ringing for the next one`() {
        ringing.add(sip(hasAlert = false).copy(quiet = true))
        assertNull(ringing.heard)
        assertTrue("Telecom would not ring for the SIM call", ringing.anotherRings(RingTransport.CELLULAR))
        ringing.add(sim())
        assertEquals("sim1", ringing.heard?.owner)
        ringing.remove("sim1")
        assertNull(ringing.heard)
    }
}
