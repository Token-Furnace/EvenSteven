package org.evensteven.phone.telecom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure role snapshot used by the screening coordinator: holding the
 * CALL_SCREENING role is the only app-side authorization.
 */
class ScreeningRoleSnapshotTest {

    @Test
    fun roleHolderOwnsTheEligibleComponentAndAuthorization() {
        val snapshot = screeningRoleSnapshot(
            nowMs = 1234L,
            sdkInt = 35,
            roleAvailable = true,
            roleHeld = true,
        )
        assertEquals(1234L, snapshot.takenAtMs)
        assertEquals(35, snapshot.sdkInt)
        assertTrue(snapshot.roleAvailable)
        assertTrue(snapshot.roleHeld)
        assertTrue(snapshot.ownComponentEligible)
        assertTrue(snapshot.screeningPermissionGranted)
    }

    @Test
    fun missingRoleNeverAuthorizesScreening() {
        val snapshot = screeningRoleSnapshot(
            nowMs = 0L,
            sdkInt = 35,
            roleAvailable = true,
            roleHeld = false,
        )
        assertTrue(snapshot.roleAvailable)
        assertFalse(snapshot.roleHeld)
        assertFalse(snapshot.ownComponentEligible)
        assertFalse(snapshot.screeningPermissionGranted)
    }

    @Test
    fun unavailableRoleNeverAuthorizesScreening() {
        val snapshot = screeningRoleSnapshot(
            nowMs = 0L,
            sdkInt = 35,
            roleAvailable = false,
            roleHeld = false,
        )
        assertFalse(snapshot.roleAvailable)
        assertFalse(snapshot.roleHeld)
        assertFalse(snapshot.ownComponentEligible)
        assertFalse(snapshot.screeningPermissionGranted)
    }

    @Test
    fun unsupportedSdkFieldNeverGates_roleHeldStillAuthorizes() {
        // Floor 33 (#851): a snapshot carrying a pre-33 sdkInt value is still
        // only data; roleHeld is the authorization.
        val snapshot = screeningRoleSnapshot(
            nowMs = 0L,
            sdkInt = 28,
            roleAvailable = true,
            roleHeld = true,
        )
        assertTrue(snapshot.roleAvailable)
        assertTrue(snapshot.roleHeld)
        assertTrue(snapshot.ownComponentEligible)
        assertTrue(snapshot.screeningPermissionGranted)
    }
}
