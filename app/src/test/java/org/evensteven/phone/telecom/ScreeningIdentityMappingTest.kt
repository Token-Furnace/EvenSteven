package org.evensteven.phone.telecom

import org.evensteven.phone.screening.CallerIdentity
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Issue #36 (PR1): a blank Telecom display name is only a confirmed unsaved
 * caller when the name could actually have been resolved (contacts permission
 * granted); otherwise identity is unattributable and the rules must fail open
 * via [CallerIdentity.ContactsUnavailable]. The API 30 display-name gate is
 * gone at the #851 floor (33), so only the permission decides.
 */
class ScreeningIdentityMappingTest {

    @Test
    fun nonBlankNameIsSaved() {
        assertEquals(
            CallerIdentity.Saved("Bug"),
            callerIdentity(displayName = "Bug", contactsPermissionGranted = true)
        )
    }

    @Test
    fun resolvedNameWinsEvenWithoutPermission() {
        assertEquals(
            CallerIdentity.Saved("Bug"),
            callerIdentity(displayName = "Bug", contactsPermissionGranted = false)
        )
    }

    @Test
    fun blankNameWithResolutionAvailableIsUnsaved() {
        assertEquals(
            CallerIdentity.Unsaved,
            callerIdentity(displayName = null, contactsPermissionGranted = true)
        )
        assertEquals(
            CallerIdentity.Unsaved,
            callerIdentity(displayName = "  ", contactsPermissionGranted = true)
        )
    }

    @Test
    fun blankNameWithoutContactsPermissionIsContactsUnavailable() {
        assertEquals(
            CallerIdentity.ContactsUnavailable,
            callerIdentity(displayName = null, contactsPermissionGranted = false)
        )
        assertEquals(
            CallerIdentity.ContactsUnavailable,
            callerIdentity(displayName = "", contactsPermissionGranted = false)
        )
    }
}
