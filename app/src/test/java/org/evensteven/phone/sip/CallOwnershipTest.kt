package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CallOwnershipTest {
    private data class Leg(val address: Long, val dialog: String?, val incoming: Boolean = false)

    private val first = Leg(1, "shared")
    private val second = Leg(2, "shared")
    private val calls = mapOf("one" to first, "two" to second)
    private fun find(event: Leg, stored: Map<String, Leg> = calls) =
        stored.resolveCall(event, Leg::address, Leg::dialog) { a, b -> a.incoming == b.incoming }

    @Test fun wrapperSelectsOneLegOfFork() {
        assertEquals("two", find(second.copy()))
        assertNull(find(second.copy(address = 3)))
    }

    @Test fun reusedAddressCannotEndDifferentDialog() {
        assertNull(find(first.copy(dialog = "retired")))
    }

    @Test fun blankIdNeedsUniqueNativeAddress() {
        assertEquals("one", find(first.copy(dialog = "")))
        assertNull(find(Leg(0, null)))
    }

    @Test fun identicalAddressesRequireExactObject() {
        val ambiguous = mapOf("one" to first, "two" to first.copy())
        assertNull(find(first.copy(), ambiguous))
        assertEquals("one", find(first, ambiguous))
    }

    @Test fun pointerlessFallbackRequiresUniqueEndpointAndId() {
        val event = Leg(0, "shared")
        val single = mapOf("one" to event.copy())
        assertEquals("one", find(event, single))
        assertNull(find(event.copy(incoming = true), single))
        assertNull(find(event, single + ("two" to event.copy())))
        assertNull(find(event))
    }
}
