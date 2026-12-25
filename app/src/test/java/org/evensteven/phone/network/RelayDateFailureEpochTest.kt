package org.evensteven.phone.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayDateFailureEpochTest {

    @Test fun unknownKeyIsStale() {
        assertTrue(relayDateFailureStale(emptyMap(), 0, "h:1:TLS"))
    }

    @Test fun sameEpochApplies() {
        val epoch = mutableMapOf("h:1:TLS" to 7)
        assertFalse(relayDateFailureStale(epoch, 7, "h:1:TLS"))
    }

    @Test fun epochBumpDiscards() {
        val epoch = mutableMapOf("h:1:TLS" to 7)
        assertTrue(relayDateFailureStale(epoch, 8, "h:1:TLS"))
    }

    @Test fun clearedMapDiscards() {
        val epoch = mutableMapOf<String, Int>()
        assertTrue(relayDateFailureStale(epoch, 8, "h:1:TLS"))
    }

    @Test fun otherKeyStillAppliesAfterBumpForItsOwnEnsure() {
        val epoch = mutableMapOf("h:1:TLS" to 8, "h:2:TLS" to 8)
        assertFalse(relayDateFailureStale(epoch, 8, "h:2:TLS"))
    }
}
