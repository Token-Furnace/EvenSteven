package org.evensteven.feature

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private val MODEL_FEATURE: OptionalFeature = OptionalFeature.AMR_CODEC
private val MODEL_AVAILABILITY: FeatureAvailability =
    FeatureAvailability(installable = true, artifactPresent = true, artifactVerified = true)

/**
 * Settings presentation model (design heading 6): status matches the state,
 * actions are the lawful non-NoOp operations, busy only for in-flight states.
 */
class FeatureReadModelTest {

    @Test
    fun every_state_maps_to_its_matching_status() {
        for (state in FeatureInstallState.entries) {
            assertEquals(state.name, statusOf(state).name)
        }
    }

    @Test
    fun actions_are_the_lawful_non_noop_operations() {
        assertEquals(
            setOf(FeatureAction.INSTALL, FeatureAction.DISABLE),
            actionsOf(FeatureInstallState.ABSENT, MODEL_AVAILABILITY),
        )
        assertEquals(
            setOf(FeatureAction.CANCEL),
            actionsOf(FeatureInstallState.INSTALLING, MODEL_AVAILABILITY),
        )
        assertEquals(
            setOf(FeatureAction.INSTALL, FeatureAction.UNINSTALL, FeatureAction.DISABLE),
            actionsOf(FeatureInstallState.CANCELLED, MODEL_AVAILABILITY),
        )
        assertEquals(
            setOf(FeatureAction.START, FeatureAction.DISABLE, FeatureAction.UNINSTALL),
            actionsOf(FeatureInstallState.INSTALLED, MODEL_AVAILABILITY),
        )
        assertEquals(
            setOf(FeatureAction.STOP, FeatureAction.DISABLE),
            actionsOf(FeatureInstallState.STARTING, MODEL_AVAILABILITY),
        )
        assertEquals(
            setOf(FeatureAction.STOP, FeatureAction.DISABLE),
            actionsOf(FeatureInstallState.READY, MODEL_AVAILABILITY),
        )
        assertEquals(
            setOf(
                FeatureAction.INSTALL,
                FeatureAction.START,
                FeatureAction.UNINSTALL,
                FeatureAction.DISABLE,
            ),
            actionsOf(FeatureInstallState.FAILED, MODEL_AVAILABILITY),
        )
        assertEquals(
            setOf(FeatureAction.ENABLE, FeatureAction.UNINSTALL),
            actionsOf(FeatureInstallState.DISABLED, MODEL_AVAILABILITY),
        )
    }

    @Test
    fun not_installable_hides_install_actions() {
        val unavailable = MODEL_AVAILABILITY.copy(installable = false)
        assertFalse(FeatureAction.INSTALL in actionsOf(FeatureInstallState.ABSENT, unavailable))
        assertFalse(FeatureAction.INSTALL in actionsOf(FeatureInstallState.CANCELLED, unavailable))
        assertFalse(FeatureAction.INSTALL in actionsOf(FeatureInstallState.FAILED, unavailable))
    }

    @Test
    fun busy_is_only_reported_for_in_flight_states() {
        for (state in FeatureInstallState.entries) {
            val busy = presentationOf(MODEL_FEATURE, state, MODEL_AVAILABILITY).busy
            assertEquals(
                "$state busy",
                state == FeatureInstallState.INSTALLING || state == FeatureInstallState.STARTING,
                busy,
            )
        }
    }

    @Test
    fun presentation_is_fully_derived() {
        val presentation = presentationOf(
            MODEL_FEATURE,
            FeatureInstallState.READY,
            MODEL_AVAILABILITY,
        )
        assertEquals(
            FeaturePresentation(
                feature = MODEL_FEATURE,
                state = FeatureInstallState.READY,
                availability = MODEL_AVAILABILITY,
                status = FeatureStatus.READY,
                actions = setOf(FeatureAction.STOP, FeatureAction.DISABLE),
                busy = false,
            ),
            presentation,
        )
        assertTrue(presentation.actions.isNotEmpty())
    }
}
