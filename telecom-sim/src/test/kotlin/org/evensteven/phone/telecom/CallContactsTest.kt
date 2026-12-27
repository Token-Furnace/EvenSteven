package org.evensteven.phone.telecom

import org.junit.Assert.*
import org.junit.Test

class CallContactsTest {
    private val contacts = CallContacts<Any, String>()
    private val call = Any()
    private val pending = mutableListOf<(String?) -> Boolean>()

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

    @Test fun invalidateRelaunchesAndResolvesTheNewValue() {
        assertNull(read("1"))
        assertTrue(pending[0]("Alice"))
        assertEquals("Alice", read("1"))
        contacts.invalidate(call)
        assertNull(read("1"))
        assertEquals(2, pending.size)
        assertTrue(pending[1]("Alicia"))
        assertEquals("Alicia", read("1"))
    }

    @Test fun deletedContactCompletesNullAndReadsAsNull() {
        assertNull(read("1"))
        assertTrue(pending[0]("Alice"))
        contacts.invalidate(call)
        assertNull(read("1"))
        assertTrue(pending[1](null))
        assertNull(read("1"))
        assertEquals(2, pending.size)
    }

    @Test fun staleCompletionStartedBeforeInvalidateIsRejected() {
        assertNull(read("1"))
        contacts.invalidate(call)
        assertNull(read("1"))
        assertFalse(pending[0]("Stale"))
        assertNull(read("1"))
        assertTrue(pending[1]("New"))
        assertEquals("New", read("1"))
    }

    @Test fun contactCreatedAfterMissIsRecoveredAfterInvalidate() {
        assertNull(read("1"))
        assertTrue(pending[0](null))
        assertNull(read("1"))
        assertEquals(1, pending.size)
        contacts.invalidate(call)
        assertNull(read("1"))
        assertEquals(2, pending.size)
        assertTrue(pending[1]("Bob"))
        assertEquals("Bob", read("1"))
    }

    @Test fun invalidateAllRelaunchesEveryCall() {
        val other = Any()
        assertNull(read("1"))
        assertNull(read("1", other))
        assertTrue(pending[0]("Alice"))
        assertTrue(pending[1]("Carol"))
        contacts.invalidateAll()
        assertNull(read("1"))
        assertNull(read("1", other))
        assertEquals(4, pending.size)
        assertTrue(pending[2]("Alicia"))
        assertTrue(pending[3]("Caroline"))
        assertEquals("Alicia", read("1"))
        assertEquals("Caroline", read("1", other))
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

    @Test fun forgetUnknownCallIsNoOp() {
        val unknown = Any()
        assertNull(read("1"))
        contacts.forget(unknown)
        assertTrue(pending.single()("Alice"))
        contacts.forget(unknown)
        assertEquals("Alice", read("1"))
        assertEquals(1, pending.size)
    }

    @Test fun resolveAfterClearRelaunchesFreshEvenForCompletedContact() {
        assertNull(read("1"))
        assertTrue(pending[0]("Alice"))
        assertEquals("Alice", read("1"))
        contacts.clear()
        assertNull(read("1"))
        assertEquals(2, pending.size)
        assertTrue(pending[1]("Alicia"))
        assertEquals("Alicia", read("1"))
    }

    @Test fun nullKeyResultDoesNotSatisfyAssignedLineRead() {
        assertNull(contacts.resolve(call, "1") { pending.add(it) })
        assertTrue(pending[0](null))
        assertNull(contacts.resolve(call, "1", key = "SIM-A") { pending.add(it) })
        assertEquals(2, pending.size)
        assertTrue(pending[1]("Voicemail"))
        assertEquals("Voicemail", contacts.resolve(call, "1", key = "SIM-A") { pending.add(it) })
    }

    @Test fun simChangeRelaunchesAndDoesNotReusePriorSimResult() {
        assertNull(contacts.resolve(call, "1", key = "SIM-A") { pending.add(it) })
        assertTrue(pending[0]("A-name"))
        assertEquals("A-name", contacts.resolve(call, "1", key = "SIM-A") { pending.add(it) })
        assertNull(contacts.resolve(call, "1", key = "SIM-B") { pending.add(it) })
        assertEquals(2, pending.size)
        assertTrue(pending[1]("B-name"))
        assertEquals("B-name", contacts.resolve(call, "1", key = "SIM-B") { pending.add(it) })
    }

    @Test fun delayedCompletionForSupersededKeyIsDiscarded() {
        assertNull(contacts.resolve(call, "1", key = "SIM-A") { pending.add(it) })
        assertNull(contacts.resolve(call, "1", key = "SIM-B") { pending.add(it) })
        assertEquals(2, pending.size)
        assertFalse(pending[0]("stale"))
        assertNull(contacts.resolve(call, "1", key = "SIM-B") { pending.add(it) })
        assertTrue(pending[1]("B-name"))
        assertEquals("B-name", contacts.resolve(call, "1", key = "SIM-B") { pending.add(it) })
    }

    @Test fun sameExtraKeyReusesPendingAndCompletedRequest() {
        assertNull(contacts.resolve(call, "1", key = "SIM-A") { pending.add(it) })
        assertNull(contacts.resolve(call, "1", key = "SIM-A") { pending.add(it) })
        assertEquals(1, pending.size)
        assertTrue(pending[0]("A-name"))
        assertEquals("A-name", contacts.resolve(call, "1", key = "SIM-A") { pending.add(it) })
        assertEquals(1, pending.size)
    }

    @Test fun omittedExtraKeyRetainsDefaultReuseBehavior() {
        assertNull(read("1"))
        assertNull(read("1"))
        assertEquals(1, pending.size)
        assertTrue(pending[0]("Alice"))
        assertEquals("Alice", read("1"))
        assertEquals(1, pending.size)
    }
}
