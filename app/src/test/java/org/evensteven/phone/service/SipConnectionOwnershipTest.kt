package org.evensteven.phone.service

import org.junit.Assert.*
import org.junit.Test

class SipConnectionOwnershipTest {
    private data class Connection(val id: String)
    private val first = Connection("a")
    private val bindings = mutableMapOf("a" to first)

    @Test fun identicalFieldsDoNotGiveADuplicateControl() {
        assertTrue(bindings.ownsSipConnection("a", "a", first))
        assertFalse(bindings.ownsSipConnection("a", "a", first.copy()))
    }

    @Test fun replacingTheCallRevokesOldCallbacksEvenBeforeRemoval() {
        assertFalse(bindings.ownsSipConnection("b", "a", first))
        assertFalse(bindings.ownsSipConnection(null, "a", first))
        bindings.clear()
        assertFalse(bindings.ownsSipConnection("a", "a", first))
    }

    @Test fun missingAndBlankCallbackIdsAreNeverOwners() {
        bindings[""] = first
        assertFalse(bindings.ownsSipConnection("", "", first))
        assertFalse(bindings.ownsSipConnection(null, null, first))
    }
}
