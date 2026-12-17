package org.evensteven.smsprovider

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Truth table for [eligibilityOf] (issue #38 F1): the five snapshot
 * booleans collapse to the five eligibility states, including precedence
 * between rules.
 */
class SmsEligibilityTest {

    private fun snapshot(
        roleSupported: Boolean = true,
        roleAvailable: Boolean = true,
        roleHeld: Boolean,
        wasHeld: Boolean,
        permissionsGranted: Boolean,
    ): SmsRoleSnapshot = SmsRoleSnapshot(
        roleSupported = roleSupported,
        roleAvailable = roleAvailable,
        roleHeld = roleHeld,
        wasHeld = wasHeld,
        permissionsGranted = permissionsGranted,
    )

    @Test
    fun unsupported_is_unavailable_even_when_held_granted_and_previously_held() {
        assertEquals(
            SmsEligibility.UNAVAILABLE,
            eligibilityOf(
                snapshot(
                    roleSupported = false,
                    roleHeld = true,
                    wasHeld = true,
                    permissionsGranted = true,
                ),
            ),
        )
    }

    @Test
    fun unavailable_is_unavailable_even_when_held_and_granted() {
        assertEquals(
            SmsEligibility.UNAVAILABLE,
            eligibilityOf(
                snapshot(
                    roleAvailable = false,
                    roleHeld = true,
                    wasHeld = false,
                    permissionsGranted = true,
                ),
            ),
        )
    }

    @Test
    fun unavailable_beats_revoked() {
        assertEquals(
            SmsEligibility.UNAVAILABLE,
            eligibilityOf(
                snapshot(
                    roleAvailable = false,
                    roleHeld = false,
                    wasHeld = true,
                    permissionsGranted = false,
                ),
            ),
        )
    }

    @Test
    fun ready_when_held_and_permissions_granted() {
        assertEquals(
            SmsEligibility.READY,
            eligibilityOf(
                snapshot(
                    roleHeld = true,
                    wasHeld = false,
                    permissionsGranted = true,
                ),
            ),
        )
    }

    @Test
    fun ready_when_held_and_permissions_granted_and_previously_held() {
        // wasHeld is irrelevant when the role is held.
        assertEquals(
            SmsEligibility.READY,
            eligibilityOf(
                snapshot(
                    roleHeld = true,
                    wasHeld = true,
                    permissionsGranted = true,
                ),
            ),
        )
    }

    @Test
    fun missing_permission_when_held_and_permissions_not_granted() {
        assertEquals(
            SmsEligibility.MISSING_PERMISSION,
            eligibilityOf(
                snapshot(
                    roleHeld = true,
                    wasHeld = false,
                    permissionsGranted = false,
                ),
            ),
        )
    }

    @Test
    fun missing_permission_beats_revoked_when_previously_held() {
        // Held now, so MISSING_PERMISSION and REVOKED are disjoint even
        // though wasHeld is true.
        assertEquals(
            SmsEligibility.MISSING_PERMISSION,
            eligibilityOf(
                snapshot(
                    roleHeld = true,
                    wasHeld = true,
                    permissionsGranted = false,
                ),
            ),
        )
    }

    @Test
    fun revoked_when_not_held_but_previously_held_and_permissions_granted() {
        // permissionsGranted is irrelevant when the role is not held.
        assertEquals(
            SmsEligibility.REVOKED,
            eligibilityOf(
                snapshot(
                    roleHeld = false,
                    wasHeld = true,
                    permissionsGranted = true,
                ),
            ),
        )
    }

    @Test
    fun revoked_when_not_held_but_previously_held_and_permissions_not_granted() {
        assertEquals(
            SmsEligibility.REVOKED,
            eligibilityOf(
                snapshot(
                    roleHeld = false,
                    wasHeld = true,
                    permissionsGranted = false,
                ),
            ),
        )
    }

    @Test
    fun not_held_when_never_held_and_permissions_granted() {
        assertEquals(
            SmsEligibility.NOT_HELD,
            eligibilityOf(
                snapshot(
                    roleHeld = false,
                    wasHeld = false,
                    permissionsGranted = true,
                ),
            ),
        )
    }

    @Test
    fun not_held_when_never_held_and_permissions_not_granted() {
        assertEquals(
            SmsEligibility.NOT_HELD,
            eligibilityOf(
                snapshot(
                    roleHeld = false,
                    wasHeld = false,
                    permissionsGranted = false,
                ),
            ),
        )
    }
}
