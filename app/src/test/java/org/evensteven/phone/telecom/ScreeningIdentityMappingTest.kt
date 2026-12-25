package org.evensteven.phone.telecom

import org.evensteven.phone.screening.CallerIdentity
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Issue #36 (PR1): a blank Telecom display name is only a confirmed unsaved
 * caller when the name could actually have been resolved (API 30+ and the
 * contacts permission granted); otherwise identity is unattributable and
 * the rules must fail open via [CallerIdentity.ContactsUnavailable].
 */
class ScreeningIdentityMappingTest {

    @Test
    fun nonBlankNameIsSaved() {
        assertEquals(
            CallerIdentity.Saved("Bug"),
            callerIdentity(displayName = "Bug", sdkInt = 35, contactsPermissionGranted = true)
        )
    }

    @Test
    fun resolvedNameWinsEvenBelowApi30OrWithoutPermission() {
        assertEquals(
            CallerIdentity.Saved("Bug"),
            callerIdentity(displayName = "Bug", sdkInt = 29, contactsPermissionGranted = false)
        )
    }

    @Test
    fun blankNameWithResolutionAvailableIsUnsaved() {
        assertEquals(
            CallerIdentity.Unsaved,
            callerIdentity(displayName = null, sdkInt = 35, contactsPermissionGranted = true)
        )
        assertEquals(
            CallerIdentity.Unsaved,
            callerIdentity(displayName = "  ", sdkInt = 30, contactsPermissionGranted = true)
        )
    }

    @Test
    fun blankNameBelowApi30IsContactsUnavailable() {
        assertEquals(
            CallerIdentity.ContactsUnavailable,
            callerIdentity(displayName = null, sdkInt = 29, contactsPermissionGranted = true)
        )
    }

    @Test
    fun blankNameWithoutContactsPermissionIsContactsUnavailable() {
        assertEquals(
            CallerIdentity.ContactsUnavailable,
            callerIdentity(displayName = null, sdkInt = 35, contactsPermissionGranted = false)
        )
        assertEquals(
            CallerIdentity.ContactsUnavailable,
            callerIdentity(displayName = "", sdkInt = 35, contactsPermissionGranted = false)
        )
    }
}
