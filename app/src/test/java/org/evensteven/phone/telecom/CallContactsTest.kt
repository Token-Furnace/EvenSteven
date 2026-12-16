package org.evensteven.phone.telecom

import org.junit.Assert.*
import org.junit.Test

class CallContactsTest {
    private val contacts = CallContacts<Any, String>()
    private val call = Any()
    private val pending = mutableListOf<(String) -> Boolean>()

    private fun read(number: String, owner: Any = call) =
        contacts.resolve(owner, number) { pending.add(it) }

    @Test fun sameNumberOnSeparateCallsDoesNotShareNames() {
        assertNull(read("1"))
        assertTrue(pending.single()("Alice"))
        assertEquals("Alice", read("1"))
        assertNull(read("1", Any()))
        assertEquals(2, pending.size)
    }

    @Test fun numberChangesInvalidateOldCompletionsEvenAfterReturningToOriginalNumber() {
        assertNull(read("1"))
        assertNull(read("2"))
        assertNull(read("1"))
        assertFalse(pending[0]("Old"))
        assertFalse(pending[1]("Other"))
        assertTrue(pending[2]("New"))
        assertEquals("New", read("1"))
    }

    @Test fun repeatedRefreshDoesNotRequeryAMissingContact() {
        repeat(5) { assertNull(read("1")) }
        assertEquals(1, pending.size)
    }

    @Test fun withheldNumberDropsContactAndDoesNotStartLookup() {
        read("1")
        assertNull(read(""))
        assertFalse(pending.single()("Old"))
        assertNull(read("1"))
    }

    @Test fun removalAndServiceReplacementDiscardOutstandingQueries() {
        read("1")
        contacts.forget(call)
        read("1")
        assertFalse(pending[0]("Removed"))
        contacts.clear()
        assertFalse(pending[1]("Detached"))
        assertNull(read("1"))
    }
}
