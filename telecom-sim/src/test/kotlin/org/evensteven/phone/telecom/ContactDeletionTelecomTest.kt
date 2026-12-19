package org.evensteven.phone.telecom

import org.evensteven.phone.model.CallerPresentation
import org.evensteven.phone.model.presentationAllowsIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #37 contact-deletion cases for the telecom lookup layer, landed
 * from the staged :data suite (135-super) after CallerIdentityLookupGuard
 * and CallContacts moved to :telecom-sim; :data tests cannot see them.
 * Adjacent coverage: CallerIdentityLookupGuardTest (gate matrix) and
 * CallContactsTest (deletion/invalidate flows).
 */
class ContactDeletionTelecomTest {

    @Test
    fun staleLookupCompletionIsNeverAppliedNorCached() {
        // file:line es-e2ee04e4/telecom-sim/src/main/kotlin/org/evensteven/phone/telecom/CallerIdentityLookupGuard.kt:61
        // Pure gate: any false input discards the completion without touching a cache.
        assertFalse("not current", shouldApplyLookupResult(
            isCurrent = false, hasPermission = true, allowsLookup = true,
            currentNumber = "+1555000101", queriedNumber = "+1555000101",
        ))
        assertFalse("no permission", shouldApplyLookupResult(
            isCurrent = true, hasPermission = false, allowsLookup = true,
            currentNumber = "+1555000101", queriedNumber = "+1555000101",
        ))
        assertFalse("lookup not allowed (restricted/unavailable/unknown/payphone)", shouldApplyLookupResult(
            isCurrent = true, hasPermission = true, allowsLookup = false,
            currentNumber = "+1555000101", queriedNumber = "+1555000101",
        ))
        assertFalse("number changed (replaced/invalidated)", shouldApplyLookupResult(
            isCurrent = true, hasPermission = true, allowsLookup = true,
            currentNumber = "+1555000102", queriedNumber = "+1555000101",
        ))
        // Only the fully-valid generation applies; everything else is dropped,
        // so a deleted contact's stale name is never written to any cache.
        assertTrue("all current/permitted/allowed/same-number applies", shouldApplyLookupResult(
            isCurrent = true, hasPermission = true, allowsLookup = true,
            currentNumber = "+1555000101", queriedNumber = "+1555000101",
        ))
    }

    @Test
    fun completedNullLookupIsAuthoritativeNotFound() {
        // file:line es-e2ee04e4/app/src/main/java/org/evensteven/phone/telecom/CallContacts.kt:12
        val contacts = CallContacts<String, String>()
        var lookups = 0
        val resolved = contacts.resolve("call-1", "+1555000101") { contact ->
            lookups++
            contact(null) // contact deleted -> completed null is authoritative not-found
            true
        }
        assertNull(resolved) // display layer must fall back to raw number / withheld label
        assertEquals(1, lookups)
        // Same-number read never relaunches; the completed null stands.
        val again = contacts.resolve("call-1", "+1555000101") { contact ->
            lookups++
            contact("Alice")
            true
        }
        assertNull(again)
        assertEquals(1, lookups) // no relaunch for same number
        // Invalidation (contact-deletion run) drops the request so the next
        // resolve relaunches the lookup rather than serving a stale cached name.
        contacts.invalidate("call-1")
        val refreshed = contacts.resolve("call-1", "+1555000101") { contact ->
            lookups++
            contact(null)
            true
        }
        assertNull(refreshed)
        assertEquals(2, lookups)
    }


    /**
     * #517 HOLD fix 3: the zero-lookup invariant traversed through the
     * REAL production boundary — presentationAllowsIdentity's allowLookup
     * feeding shouldApplyLookupResult — instead of the staged suite's
     * self-called fake counter. For every non-ALLOWED presentation the
     * guard discards, so no lookup completion can ever be applied.
     */
    @Test
    fun lookupGateFollowsPresentationAllowLookup() {
        for (pres in CallerPresentation.entries) {
            val allows = presentationAllowsIdentity(
                pres, CallerPresentation.ALLOWED,
            ).allowLookup
            assertEquals(
                "guard must follow allowLookup for $pres",
                pres == CallerPresentation.ALLOWED,
                shouldApplyLookupResult(
                    isCurrent = true,
                    hasPermission = true,
                    allowsLookup = allows,
                    currentNumber = "+1555000101",
                    queriedNumber = "+1555000101",
                ),
            )
        }
    }
}
