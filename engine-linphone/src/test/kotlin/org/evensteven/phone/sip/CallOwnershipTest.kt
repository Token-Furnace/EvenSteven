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

    // #1371: resolveCall can return a key for an event that is not provably
    // the same call (blank Call-ID + reused pointer, or different dialog).
    // The engine must treat that as a second call and report the refusal,
    // not silently drop it.

    @Test fun sameObjectIsSameCall() {
        val event = Leg(1, "shared")
        val map = mapOf("one" to event)
        assertEquals(
            IncomingCallOwnership.SAME_CALL,
            map.incomingCallOwnership(event, "one", Leg::address, Leg::dialog) { a, b -> a.incoming == b.incoming }
        )
    }

    @Test fun sameCallIdSamePointerSameEndpointIsSameCall() {
        val stored = Leg(1, "call-1")
        val event = Leg(1, "call-1")
        val map = mapOf("one" to stored)
        assertEquals(
            IncomingCallOwnership.SAME_CALL,
            map.incomingCallOwnership(event, "one", Leg::address, Leg::dialog) { a, b -> a.incoming == b.incoming }
        )
    }

    @Test fun reusedPointerWithBlankCallIdIsSecondCall() {
        val stored = Leg(1, "call-1")
        val event = Leg(1, "")
        val map = mapOf("one" to stored)
        assertEquals(
            IncomingCallOwnership.SECOND_CALL,
            map.incomingCallOwnership(event, "one", Leg::address, Leg::dialog) { a, b -> a.incoming == b.incoming }
        )
    }

    @Test fun differentCallIdWithReusedPointerIsSecondCall() {
        val stored = Leg(1, "call-1")
        val event = Leg(1, "call-2")
        val map = mapOf("one" to stored)
        assertEquals(
            IncomingCallOwnership.SECOND_CALL,
            map.incomingCallOwnership(event, "one", Leg::address, Leg::dialog) { a, b -> a.incoming == b.incoming }
        )
    }

    @Test fun sameCallIdButDifferentEndpointIsSecondCall() {
        val stored = Leg(1, "call-1", incoming = false)
        val event = Leg(1, "call-1", incoming = true)
        val map = mapOf("one" to stored)
        assertEquals(
            IncomingCallOwnership.SECOND_CALL,
            map.incomingCallOwnership(event, "one", Leg::address, Leg::dialog) { a, b -> a.incoming == b.incoming }
        )
    }
}
