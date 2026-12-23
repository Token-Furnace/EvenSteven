package org.evensteven.phone.ring

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #844: a SIP and a SIM call that ring together, and which one is heard next. */
class RingRequestsTest {
    private val requests = RingRequests()
    private val started = mutableListOf<String>()

    private fun put(transport: RingTransport, owner: String) = requests.put(transport, owner) { started += owner }

    @Test
    fun theOtherTransportsCallRingsAfterTheFirstEnds() {
        put(RingTransport.CELLULAR, "cell:1")
        put(RingTransport.SIP, "sip:1")
        requests.remove("sip:1")
        requests.next()?.invoke()
        assertEquals(listOf("cell:1"), started)
        requests.remove("cell:1")
        assertNull(requests.next())
    }

    @Test
    fun aReplacedCallOnTheSameLineNeverComesBack() {
        put(RingTransport.CELLULAR, "cell:1")
        put(RingTransport.CELLULAR, "cell:2")
        requests.remove("cell:2")
        assertNull(requests.next())
    }

    @Test
    fun aSilencedCallNeverRingsAgain() {
        put(RingTransport.CELLULAR, "cell:1")
        put(RingTransport.SIP, "sip:1")
        requests.silence("cell:1")
        requests.silence("sip:1")
        assertNull(requests.next())
        put(RingTransport.CELLULAR, "cell:1")
        assertNull(requests.next())
        assertTrue(requests.isSilenced("cell:1"))
        assertFalse(requests.isSilenced("cell:2"))
    }
}
