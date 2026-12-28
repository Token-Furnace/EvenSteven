package org.evensteven.phone.screening.scamcallcheck

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-PEI23 ENGINE unit pins (consent model per 02:07 handoff): lookup cell
 * default OFF => off by default; unknown line never sends fail-closed;
 * only ENABLED transmits; OFF refuses even opted-in contexts.
 */
class ScamCallCheckGateTest {

    @Test fun `consent off means off`() {
        assertFalse(ScamCallCheckGate.transmissionAllowed(LineLookupConsent.OFF))
    }

    @Test fun `unknown line consent never sends fail-closed`() {
        assertFalse(ScamCallCheckGate.transmissionAllowed(null))
    }

    @Test fun `consent enabled transmits`() {
        assertTrue(ScamCallCheckGate.transmissionAllowed(LineLookupConsent.ENABLED))
    }
}
