package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Issue #833: CauseChain is pure Kotlin (no android.* imports) so it is
 * host-testable on the JVM. These tests cover the never-empty contract
 * (telecomCode always has a value, 0 = UNKNOWN) and that all other fields
 * are nullable/defaulted so construction stays simple.
 */
class CauseChainTest {

    @Test
    fun defaultsAreNeverEmpty() {
        val chain = CauseChain()
        // Item 7: telecomCode always has a value; 0 = UNKNOWN, never null.
        assertEquals(0, chain.telecomCode)
        assertEquals(0L, chain.endedAtMs)
        assertEquals(false, chain.provisionalOnly)
        assertNull(chain.telecomLabel)
        assertNull(chain.telecomDescription)
        assertNull(chain.telecomReason)
        assertNull(chain.telephonyCause)
        assertNull(chain.preciseCause)
        assertNull(chain.imsCode)
        assertNull(chain.imsExtra)
        assertNull(chain.imsExtraText)
        assertNull(chain.sipStatus)
        assertNull(chain.sipReasonProtocol)
        assertNull(chain.sipReasonCause)
        assertNull(chain.sipReasonText)
        assertEquals(false, chain.isIncoming)
        assertEquals(false, chain.neverConnected)
    }

    @Test
    fun allFieldsCarryPrimitives() {
        val chain = CauseChain(
            telecomCode = 34,
            telecomLabel = "label",
            telecomDescription = "description",
            telecomReason = "reason",
            telephonyCause = 34,
            preciseCause = 34,
            imsCode = 500,
            imsExtra = 17,
            imsExtraText = "extra-text",
            sipStatus = 486,
            sipReasonProtocol = "SIP/2.0",
            sipReasonCause = 486,
            sipReasonText = "Busy Here",
            provisionalOnly = true,
            endedAtMs = 1234567890L,
        )
        assertEquals(34, chain.telecomCode)
        assertEquals("label", chain.telecomLabel)
        assertEquals("description", chain.telecomDescription)
        assertEquals("reason", chain.telecomReason)
        assertEquals(34, chain.telephonyCause)
        assertEquals(34, chain.preciseCause)
        assertEquals(500, chain.imsCode)
        assertEquals(17, chain.imsExtra)
        assertEquals("extra-text", chain.imsExtraText)
        assertEquals(486, chain.sipStatus)
        assertEquals("SIP/2.0", chain.sipReasonProtocol)
        assertEquals(486, chain.sipReasonCause)
        assertEquals("Busy Here", chain.sipReasonText)
        assertEquals(true, chain.provisionalOnly)
        assertEquals(1234567890L, chain.endedAtMs)
    }

    @Test
    fun copyIsValueBased() {
        val a = CauseChain(telecomCode = 1)
        val b = a.copy(telecomCode = 2)
        assertEquals(1, a.telecomCode)
        assertEquals(2, b.telecomCode)
    }
}
