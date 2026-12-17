package org.evensteven.smsprovider

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Truth table for [eligibilityOf] (issue #38 F1, extended by F2): the
 * snapshot booleans collapse to the five eligibility states, including
 * precedence between rules, and [smsRoleSnapshotOf] maps primitive
 * observations -- including `null` queries and failed observations -- onto
 * snapshots without changing the F1 outcomes for answered inputs.
 */
class SmsEligibilityTest {

    private fun snapshot(
        roleSupported: Boolean = true,
        roleAvailable: Boolean = true,
        roleHeld: Boolean,
        wasHeld: Boolean,
        permissionsGranted: Boolean,
        observationFailed: Boolean = false,
    ): SmsRoleSnapshot = SmsRoleSnapshot(
        roleSupported = roleSupported,
        roleAvailable = roleAvailable,
        roleHeld = roleHeld,
        wasHeld = wasHeld,
        permissionsGranted = permissionsGranted,
        observationFailed = observationFailed,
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

    @Test
    fun observation_failed_defaults_false_for_pre_f2_constructions() {
        // Existing constructions name only the five F1 fields.
        val preF2 = SmsRoleSnapshot(
            roleSupported = true,
            roleAvailable = true,
            roleHeld = true,
            wasHeld = false,
            permissionsGranted = true,
        )
        assertEquals(false, preF2.observationFailed)
        assertEquals(SmsEligibility.READY, eligibilityOf(preF2))
    }

    @Test
    fun observation_failed_beats_ready() {
        assertEquals(
            SmsEligibility.UNAVAILABLE,
            eligibilityOf(
                snapshot(
                    roleHeld = true,
                    wasHeld = true,
                    permissionsGranted = true,
                    observationFailed = true,
                ),
            ),
        )
    }

    @Test
    fun observation_failed_beats_missing_permission() {
        assertEquals(
            SmsEligibility.UNAVAILABLE,
            eligibilityOf(
                snapshot(
                    roleHeld = true,
                    wasHeld = false,
                    permissionsGranted = false,
                    observationFailed = true,
                ),
            ),
        )
    }

    @Test
    fun observation_failed_beats_revoked() {
        assertEquals(
            SmsEligibility.UNAVAILABLE,
            eligibilityOf(
                snapshot(
                    roleHeld = false,
                    wasHeld = true,
                    permissionsGranted = false,
                    observationFailed = true,
                ),
            ),
        )
    }

    @Test
    fun mapper_carries_fully_observed_snapshot_unchanged() {
        val mapped = smsRoleSnapshotOf(
            roleSupported = true,
            roleAvailable = true,
            roleHeld = true,
            wasHeld = false,
            permissionsGranted = true,
        )
        assertEquals(
            SmsRoleSnapshot(
                roleSupported = true,
                roleAvailable = true,
                roleHeld = true,
                wasHeld = false,
                permissionsGranted = true,
                observationFailed = false,
            ),
            mapped,
        )
        assertEquals(SmsEligibility.READY, eligibilityOf(mapped))
    }

    @Test
    fun mapper_null_role_available_is_failed_observation_not_answered_false() {
        val mapped = smsRoleSnapshotOf(
            roleSupported = true,
            roleAvailable = null,
            roleHeld = true,
            wasHeld = false,
            permissionsGranted = true,
        )
        assertEquals(true, mapped.observationFailed)
        assertEquals(false, mapped.roleAvailable)
        assertEquals(SmsEligibility.UNAVAILABLE, eligibilityOf(mapped))
    }

    @Test
    fun mapper_null_role_held_is_failed_observation_not_revoked() {
        val mapped = smsRoleSnapshotOf(
            roleSupported = true,
            roleAvailable = true,
            roleHeld = null,
            wasHeld = true,
            permissionsGranted = true,
        )
        assertEquals(true, mapped.observationFailed)
        assertEquals(false, mapped.roleHeld)
        assertEquals(SmsEligibility.UNAVAILABLE, eligibilityOf(mapped))
    }

    @Test
    fun mapper_explicit_observation_failed_carries_other_fields_as_passed() {
        val mapped = smsRoleSnapshotOf(
            roleSupported = true,
            roleAvailable = true,
            roleHeld = true,
            wasHeld = true,
            permissionsGranted = true,
            observationFailed = true,
        )
        assertEquals(
            SmsRoleSnapshot(
                roleSupported = true,
                roleAvailable = true,
                roleHeld = true,
                wasHeld = true,
                permissionsGranted = true,
                observationFailed = true,
            ),
            mapped,
        )
        assertEquals(SmsEligibility.UNAVAILABLE, eligibilityOf(mapped))
    }

    @Test
    fun mapper_answered_unavailable_is_not_a_failed_observation() {
        val mapped = smsRoleSnapshotOf(
            roleSupported = true,
            roleAvailable = false,
            roleHeld = false,
            wasHeld = false,
            permissionsGranted = true,
        )
        assertEquals(false, mapped.observationFailed)
        assertEquals(SmsEligibility.UNAVAILABLE, eligibilityOf(mapped))
    }

    @Test
    fun mapper_unsupported_is_caller_encoded_and_not_a_failed_observation() {
        // Below API 29 the caller passes roleSupported=false; no sdkInt here.
        val mapped = smsRoleSnapshotOf(
            roleSupported = false,
            roleAvailable = false,
            roleHeld = false,
            wasHeld = true,
            permissionsGranted = true,
        )
        assertEquals(false, mapped.observationFailed)
        assertEquals(SmsEligibility.UNAVAILABLE, eligibilityOf(mapped))
    }

    @Test
    fun mapper_observed_not_held_after_held_is_revoked_not_failed() {
        val mapped = smsRoleSnapshotOf(
            roleSupported = true,
            roleAvailable = true,
            roleHeld = false,
            wasHeld = true,
            permissionsGranted = false,
        )
        assertEquals(false, mapped.observationFailed)
        assertEquals(SmsEligibility.REVOKED, eligibilityOf(mapped))
    }
}
