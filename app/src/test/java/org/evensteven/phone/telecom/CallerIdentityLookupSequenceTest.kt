package org.evensteven.phone.telecom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #29/#30 residual sequence harness: composes the real [CallContacts]
 * cache, [CallerIdentityLookupGuard] generations and the pure
 * [shouldApplyLookupResult] apply gate exactly as `CellularCallManager`
 * wires them (lookup start gated on the presentation decision, completion
 * gated on current token + permission + current allowance + same number),
 * against a counting fake provider. Completions are queued and run by the
 * test in an explicit order, so slow/reverse-order/late arrivals are
 * deterministic. The pure layers are also pinned individually by
 * [CallContactsTest] and [CallerIdentityLookupGuardTest]; these tests pin
 * their composition sequences.
 */
private data class FakeContact(val name: String, val photoUri: String?)

class CallerIdentityLookupSequenceTest {

    private class Harness {
        val owner = Any()
        val callKey = "call-1"
        val contacts = CallContacts<Any, FakeContact>()
        val guard = CallerIdentityLookupGuard()
        /** Fake provider rows by number; an absent key completes as null. */
        val provider = mutableMapOf<String, FakeContact?>()
        /** Queued slow completions, in lookup-start order. */
        val pending = mutableListOf<() -> Boolean>()
        var lookupsStarted = 0
        var hasPermission = true
        var allowsLookup = true
        var currentNumber = ""

        /**
         * Mirrors the manager path: presentation/blank-number gates forget
         * the cache and invalidate the generation before any provider
         * access; a permitted lookup goes through [CallContacts.resolve],
         * and its completion applies only through [shouldApplyLookupResult]
         * with the allowance/permission/number re-read at completion time.
         */
        fun resolve(): FakeContact? {
            if (!allowsLookup) {
                guard.invalidate(callKey)
                contacts.forget(owner)
                return null
            }
            if (currentNumber.isBlank()) {
                guard.invalidate(callKey)
                contacts.forget(owner)
                return null
            }
            val queried = currentNumber
            return contacts.resolve(owner, queried) { complete ->
                val token = guard.begin(callKey, queried)
                lookupsStarted++
                pending += {
                    val resolved = provider[queried]
                    val applies = shouldApplyLookupResult(
                        isCurrent = guard.isCurrent(callKey, queried, token),
                        hasPermission = hasPermission,
                        allowsLookup = allowsLookup,
                        currentNumber = currentNumber,
                        queriedNumber = queried,
                    )
                    applies && complete(resolved)
                }
            }
        }

        /** Mirrors the contacts-change refresh task. */
        fun contactsChanged() {
            guard.invalidateAll()
            contacts.invalidateAll()
        }

        /** Mirrors service teardown. */
        fun teardown() {
            guard.invalidateAll()
            contacts.clear()
        }
    }

    @Test
    fun lookupStartsWhenPermittedNumberArrivesAfterEmptyHandle() {
        val h = Harness()
        h.allowsLookup = true
        h.currentNumber = ""
        assertNull(h.resolve())
        assertEquals(0, h.lookupsStarted)
        assertTrue(h.pending.isEmpty())

        // The number arrives late (onDetailsChanged): lookup starts now.
        h.provider["+15550001"] = FakeContact("Alice", "content://photo/1")
        h.currentNumber = "+15550001"
        assertNull(h.resolve())
        assertEquals(1, h.lookupsStarted)

        assertTrue(h.pending.single()())
        assertEquals("Alice", h.resolve()?.name)
        assertEquals(1, h.lookupsStarted) // same number never relaunches
    }

    @Test
    fun allowedToRestrictedTransitionDiscardsInFlightAndCachedPhoto() {
        // Cached contact (with photo) is dropped by the transition.
        val cached = Harness()
        cached.provider["+15550001"] = FakeContact("Alice", "content://photo/1")
        cached.currentNumber = "+15550001"
        assertNull(cached.resolve())
        assertTrue(cached.pending.single()())
        assertEquals("content://photo/1", cached.resolve()?.photoUri)

        cached.allowsLookup = false
        assertNull(cached.resolve())
        assertNull(cached.resolve())
        assertEquals(1, cached.lookupsStarted) // restriction starts no lookup

        // An in-flight completion landing after the transition is discarded.
        val inFlight = Harness()
        inFlight.provider["+15550001"] = FakeContact("Alice", "content://photo/1")
        inFlight.currentNumber = "+15550001"
        assertNull(inFlight.resolve())
        assertEquals(1, inFlight.lookupsStarted)

        inFlight.allowsLookup = false
        assertNull(inFlight.resolve())
        assertFalse(inFlight.pending[0]())
        assertEquals(1, inFlight.lookupsStarted)

        // Re-allowing relaunches a fresh lookup that may apply.
        inFlight.allowsLookup = true
        assertNull(inFlight.resolve())
        assertEquals(2, inFlight.lookupsStarted)
        assertTrue(inFlight.pending[1]())
        assertEquals("Alice", inFlight.resolve()?.name)
    }

    @Test
    fun reverseOrderCompletionsApplyOnlyLatestNumber() {
        val h = Harness()
        h.provider["+15550001"] = FakeContact("Alice", null)
        h.provider["+15550002"] = FakeContact("Bob", null)

        h.currentNumber = "+15550001"
        assertNull(h.resolve())
        h.currentNumber = "+15550002"
        assertNull(h.resolve())
        assertEquals(2, h.lookupsStarted)

        // Latest number completes first and applies; the stale one lands
        // afterwards and must be discarded.
        assertTrue(h.pending[1]())
        assertFalse(h.pending[0]())
        assertEquals("Bob", h.resolve()?.name)
    }

    @Test
    fun contactEditedThenDeletedRefreshesToNull() {
        val h = Harness()
        h.provider["+15550001"] = FakeContact("Alice", null)
        h.currentNumber = "+15550001"
        assertNull(h.resolve())
        assertTrue(h.pending[0]())
        assertEquals("Alice", h.resolve()?.name)

        // Edit: contacts-change invalidation relaunches; new name applies.
        h.provider["+15550001"] = FakeContact("Alicia", null)
        h.contactsChanged()
        assertNull(h.resolve())
        assertTrue(h.pending[1]())
        assertEquals("Alicia", h.resolve()?.name)

        // Delete: the relaunch completes null (authoritative not-found).
        h.provider.remove("+15550001")
        h.contactsChanged()
        assertNull(h.resolve())
        assertTrue(h.pending[2]())
        assertNull(h.resolve())
        assertEquals(3, h.lookupsStarted)
    }

    @Test
    fun slowCompletionAfterTeardownDiscardedEvenIfKeyReused() {
        val h = Harness()
        h.provider["+15550001"] = FakeContact("Alice", null)
        h.currentNumber = "+15550001"
        assertNull(h.resolve())
        assertEquals(1, h.lookupsStarted)

        h.teardown()

        // The same key/number is reused by a later call: fresh generation.
        assertNull(h.resolve())
        assertEquals(2, h.lookupsStarted)
        assertFalse(h.pending[0]()) // pre-teardown slow completion: discarded
        assertNull(h.resolve())
        assertTrue(h.pending[1]())
        assertEquals("Alice", h.resolve()?.name)
    }

    @Test
    fun restrictedNumberNeverStartsProviderLookup() {
        val h = Harness()
        h.provider["+15550001"] = FakeContact("Alice", "content://photo/1")
        h.currentNumber = "+15550001"
        h.allowsLookup = false

        assertNull(h.resolve())
        assertEquals(0, h.lookupsStarted)
        assertTrue(h.pending.isEmpty())
    }

    @Test
    fun permissionLossAtCompletionDiscardsResult() {
        val h = Harness()
        h.provider["+15550001"] = FakeContact("Alice", null)
        h.currentNumber = "+15550001"
        assertNull(h.resolve())
        assertEquals(1, h.lookupsStarted)

        h.hasPermission = false
        assertFalse(h.pending.single()())
        // Nothing was applied; the same-number request is still pending.
        assertNull(h.resolve())
        assertEquals(1, h.lookupsStarted)
    }
}
