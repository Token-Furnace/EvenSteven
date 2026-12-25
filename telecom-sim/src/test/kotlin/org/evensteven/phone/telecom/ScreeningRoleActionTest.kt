package org.evensteven.phone.telecom

import org.evensteven.phone.screening.RoleSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Matrix for the pure CALL_SCREENING request decision.
 *
 * Screening is independent and opt-in: the decision never consults (and can
 * never change) the default-dialer, Phone or SMS roles.
 */
class ScreeningRoleActionTest {

    private fun state(
        supported: Boolean = true,
        roleAvailable: Boolean = true,
        roleHeld: Boolean = false,
    ) = ScreeningRoleState(
        supported = supported,
        roleAvailable = roleAvailable,
        roleHeld = roleHeld,
    )

    @Test
    fun availableAndNotHeldRequestsScreening() {
        assertEquals(
            ScreeningRoleAction.REQUEST_SCREENING,
            decideScreeningRoleAction(state(roleAvailable = true, roleHeld = false)),
        )
    }

    @Test
    fun heldRoleNeedsNoRequest() {
        assertEquals(
            ScreeningRoleAction.ALREADY_HELD,
            decideScreeningRoleAction(state(roleAvailable = true, roleHeld = true)),
        )
    }

    @Test
    fun unavailableAndNotHeldOpensDefaultAppsSettings() {
        // Samsung shape: supported SDK, RoleManager reports the role
        // unavailable, not held. No role-request intent may be created,
        // but the settings path must still be offered.
        assertEquals(
            ScreeningRoleAction.OPEN_DEFAULT_APPS_SETTINGS,
            decideScreeningRoleAction(state(roleAvailable = false, roleHeld = false)),
        )
    }

    @Test
    fun unsupportedSdkIsUnavailable() {
        assertEquals(
            ScreeningRoleAction.UNAVAILABLE,
            decideScreeningRoleAction(state(supported = false)),
        )
    }

    @Test
    fun unsupportedSdkWinsOverAStaleHeldFlag() {
        assertEquals(
            ScreeningRoleAction.UNAVAILABLE,
            decideScreeningRoleAction(state(supported = false, roleAvailable = true, roleHeld = true)),
        )
    }

    @Test
    fun heldRoleWinsOverUnavailableAvailability() {
        // Samsung reports isRoleAvailable=false even for a held role;
        // held must still display as held, never as unavailable.
        assertEquals(
            ScreeningRoleAction.ALREADY_HELD,
            decideScreeningRoleAction(state(roleAvailable = false, roleHeld = true)),
        )
    }

    @Test
    fun snapshotBelowMinSdkIsUnsupportedAndNeverRequests() {
        val state = ScreeningRoleState.fromSnapshot(
            RoleSnapshot(
                takenAtMs = 0L,
                sdkInt = 28,
                roleAvailable = true,
                roleHeld = true,
                ownComponentEligible = true,
            )
        )
        assertFalse(state.supported)
        assertEquals(ScreeningRoleAction.UNAVAILABLE, decideScreeningRoleAction(state))
    }

    @Test
    fun snapshotAtMinSdkCarriesRoleFields() {
        val snapshot = RoleSnapshot(
            takenAtMs = 0L,
            sdkInt = 29,
            roleAvailable = true,
            roleHeld = false,
            ownComponentEligible = false,
        )
        val state = ScreeningRoleState.fromSnapshot(snapshot)
        assertTrue(state.supported)
        assertTrue(state.roleAvailable)
        assertFalse(state.roleHeld)
        assertEquals(ScreeningRoleAction.REQUEST_SCREENING, decideScreeningRoleAction(state))
    }

    @Test
    fun snapshotSamsungShapeHeldDespiteUnavailable() {
        val held = ScreeningRoleState.fromSnapshot(
            RoleSnapshot(
                takenAtMs = 0L,
                sdkInt = 35,
                roleAvailable = false,
                roleHeld = true,
                ownComponentEligible = true,
            )
        )
        assertTrue(held.supported)
        assertEquals(ScreeningRoleAction.ALREADY_HELD, decideScreeningRoleAction(held))

        val notHeld = ScreeningRoleState.fromSnapshot(
            RoleSnapshot(
                takenAtMs = 0L,
                sdkInt = 35,
                roleAvailable = false,
                roleHeld = false,
                ownComponentEligible = false,
            )
        )
        assertEquals(
            ScreeningRoleAction.OPEN_DEFAULT_APPS_SETTINGS,
            decideScreeningRoleAction(notHeld),
        )
    }
}
