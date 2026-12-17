package org.evensteven.feature

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private val RECONCILE_FEATURE: OptionalFeature = OptionalFeature.AMR_CODEC

/**
 * Restart reconciliation (design heading 4): one case per persisted-state
 * row, plus probe-once, epoch bump and persist-before-publish.
 */
class FeatureManagerReconciliationTest {

    private class Built(
        val manager: FeatureManager,
        val store: RecordingStore,
        val availability: FakeAvailabilitySource,
        val installer: RecordingInstaller,
        val starter: RecordingStarter,
        val listener: RecordingListener,
    ) {
        fun state(): FeatureInstallState = manager.snapshot().features.single().state
        fun record(): FeatureRecord = store.records.getValue(RECONCILE_FEATURE)
    }

    private fun build(
        record: FeatureRecord? = null,
        probe: FeatureAvailability = FeatureAvailability(),
        probeThrows: Boolean = false,
    ): Built {
        val availability = FakeAvailabilitySource().apply {
            answer(RECONCILE_FEATURE, probe)
            throwOnProbe = probeThrows
        }
        val store = RecordingStore(
            record?.let { mapOf(RECONCILE_FEATURE to it) } ?: emptyMap(),
        )
        val installer = RecordingInstaller()
        val starter = RecordingStarter()
        val listener = RecordingListener()
        val manager = FeatureManager(
            features = listOf(RECONCILE_FEATURE),
            store = store,
            availability = availability,
            installer = installer,
            starter = starter,
            executor = DirectExecutor(),
            listener = listener,
        )
        return Built(manager, store, availability, installer, starter, listener)
    }

    @Test
    fun no_record_with_artifact_absent_is_absent() {
        val built = build()
        assertEquals(FeatureInstallState.ABSENT, built.state())
        assertEquals(
            FeatureRecord(RECONCILE_FEATURE, FeatureInstallState.ABSENT, 1L),
            built.record(),
        )
    }

    @Test
    fun no_record_with_artifact_present_adopts_the_orphan() {
        val built = build(probe = FeatureAvailability(installable = true, artifactPresent = true))
        assertEquals(FeatureInstallState.INSTALLED, built.state())
    }

    @Test
    fun persisted_absent_is_a_tombstone_and_never_adopts_a_leftover_artifact() {
        val built = build(
            record = FeatureRecord(RECONCILE_FEATURE, FeatureInstallState.ABSENT, 2L),
            probe = FeatureAvailability(artifactPresent = true),
        )
        assertEquals(FeatureInstallState.ABSENT, built.state())
        assertEquals(listOf(RECONCILE_FEATURE), built.installer.cleanups)
        assertEquals(3L, built.record().attemptEpoch)
    }

    @Test
    fun installing_with_verified_artifact_becomes_installed_without_resuming_install() {
        val built = build(
            record = FeatureRecord(RECONCILE_FEATURE, FeatureInstallState.INSTALLING, 7L),
            probe = FeatureAvailability(
                installable = true,
                artifactPresent = true,
                artifactVerified = true,
            ),
        )
        assertEquals(FeatureInstallState.INSTALLED, built.state())
        assertEquals(8L, built.record().attemptEpoch)
        assertTrue(built.installer.attempts.isEmpty())
    }

    @Test
    fun installing_with_absent_artifact_becomes_absent_with_interrupted_cause() {
        val built = build(
            record = FeatureRecord(RECONCILE_FEATURE, FeatureInstallState.INSTALLING, 7L),
        )
        assertEquals(FeatureInstallState.ABSENT, built.state())
        assertEquals(8L, built.record().attemptEpoch)
        assertEquals(FeatureFailure.INTERRUPTED_INSTALL, built.record().lastFailure)
        assertEquals(
            FeatureFailure.INTERRUPTED_INSTALL,
            built.manager.snapshot().features.single().lastFailure,
        )
        assertTrue(built.installer.attempts.isEmpty())
        assertTrue(built.installer.cleanups.isEmpty())
    }

    @Test
    fun installing_with_partial_artifact_cleans_up_and_becomes_absent() {
        val built = build(
            record = FeatureRecord(RECONCILE_FEATURE, FeatureInstallState.INSTALLING, 7L),
            probe = FeatureAvailability(artifactPresent = true, artifactVerified = false),
        )
        assertEquals(FeatureInstallState.ABSENT, built.state())
        assertEquals(FeatureFailure.INTERRUPTED_INSTALL, built.record().lastFailure)
        assertEquals(listOf(RECONCILE_FEATURE), built.installer.cleanups)
        assertTrue(built.installer.attempts.isEmpty())
    }

    @Test
    fun cancelled_intent_is_preserved_and_a_present_artifact_is_cleaned() {
        val built = build(
            record = FeatureRecord(RECONCILE_FEATURE, FeatureInstallState.CANCELLED, 2L),
            probe = FeatureAvailability(artifactPresent = true),
        )
        assertEquals(FeatureInstallState.CANCELLED, built.state())
        assertEquals(listOf(RECONCILE_FEATURE), built.installer.cleanups)
    }

    @Test
    fun installed_with_artifact_present_stays_installed() {
        val built = build(
            record = FeatureRecord(RECONCILE_FEATURE, FeatureInstallState.INSTALLED, 2L),
            probe = FeatureAvailability(artifactPresent = true),
        )
        assertEquals(FeatureInstallState.INSTALLED, built.state())
    }

    @Test
    fun installed_with_artifact_absent_drifts_to_absent() {
        val built = build(
            record = FeatureRecord(RECONCILE_FEATURE, FeatureInstallState.INSTALLED, 2L),
        )
        assertEquals(FeatureInstallState.ABSENT, built.state())
    }

    @Test
    fun starting_with_running_runtime_becomes_ready() {
        val built = build(
            record = FeatureRecord(RECONCILE_FEATURE, FeatureInstallState.STARTING, 2L),
            probe = FeatureAvailability(artifactPresent = true, running = true),
        )
        assertEquals(FeatureInstallState.READY, built.state())
        assertEquals(false, built.record().cleanupRequired)
    }

    @Test
    fun starting_with_dead_runtime_becomes_installed_and_requires_cleanup() {
        val built = build(
            record = FeatureRecord(RECONCILE_FEATURE, FeatureInstallState.STARTING, 2L),
            probe = FeatureAvailability(artifactPresent = true, running = false),
        )
        assertEquals(FeatureInstallState.INSTALLED, built.state())
        assertEquals(true, built.record().cleanupRequired)
    }

    @Test
    fun ready_with_running_runtime_may_survive_process_death() {
        val built = build(
            record = FeatureRecord(RECONCILE_FEATURE, FeatureInstallState.READY, 2L),
            probe = FeatureAvailability(artifactPresent = true, running = true),
        )
        assertEquals(FeatureInstallState.READY, built.state())
    }

    @Test
    fun ready_without_runtime_is_never_restored_on_faith() {
        val built = build(
            record = FeatureRecord(RECONCILE_FEATURE, FeatureInstallState.READY, 2L),
            probe = FeatureAvailability(artifactPresent = true, running = false),
        )
        assertEquals(FeatureInstallState.INSTALLED, built.state())
        assertEquals(true, built.record().cleanupRequired)
    }

    @Test
    fun failed_is_trusted_even_when_the_probe_disagrees() {
        val built = build(
            record = FeatureRecord(
                RECONCILE_FEATURE,
                FeatureInstallState.FAILED,
                2L,
                lastFailure = FeatureFailure.START_FAILED,
            ),
            probe = FeatureAvailability(artifactPresent = true, running = true),
        )
        assertEquals(FeatureInstallState.FAILED, built.state())
        assertEquals(FeatureFailure.START_FAILED, built.record().lastFailure)
    }

    @Test
    fun disabled_is_preserved_and_a_running_runtime_is_stopped() {
        val built = build(
            record = FeatureRecord(RECONCILE_FEATURE, FeatureInstallState.DISABLED, 2L),
            probe = FeatureAvailability(artifactPresent = true, running = true),
        )
        assertEquals(FeatureInstallState.DISABLED, built.state())
        assertEquals(listOf(RECONCILE_FEATURE), built.starter.stops)
    }

    @Test
    fun probe_runs_exactly_once_per_feature_before_operations() {
        val built = build()
        assertEquals(listOf(RECONCILE_FEATURE), built.availability.probed)
        built.manager.install(RECONCILE_FEATURE)
        assertEquals(listOf(RECONCILE_FEATURE), built.availability.probed)
        built.manager.refreshAvailability()
        assertEquals(listOf(RECONCILE_FEATURE, RECONCILE_FEATURE), built.availability.probed)
    }

    @Test
    fun reconciliation_bumps_the_persisted_epoch() {
        val built = build(
            record = FeatureRecord(RECONCILE_FEATURE, FeatureInstallState.FAILED, 7L),
        )
        assertEquals(8L, built.record().attemptEpoch)
    }

    @Test
    fun reconciled_state_is_persisted_before_it_is_published() {
        val built = build(
            record = FeatureRecord(RECONCILE_FEATURE, FeatureInstallState.STARTING, 2L),
        )
        assertEquals(built.state(), built.store.writes.last().state)
        assertTrue(built.listener.models.isEmpty())
    }

    @Test
    fun a_throwing_probe_is_a_conservative_probe_error() {
        val built = build(probeThrows = true)
        assertEquals(FeatureInstallState.ABSENT, built.state())
        assertEquals(
            AvailabilityDetail.PROBE_ERROR,
            built.manager.snapshot().features.single().availability.detail,
        )
    }
}
