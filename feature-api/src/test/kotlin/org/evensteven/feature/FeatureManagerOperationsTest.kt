package org.evensteven.feature

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private val OP_FEATURE: OptionalFeature = OptionalFeature.AMR_CODEC

/**
 * Operation semantics (design heading 3): join/preemption, epoch filtering,
 * start settling, failure mapping, crash cleanup and write-ahead ordering.
 */
class FeatureManagerOperationsTest {

    private class Harness(
        artifactPresent: Boolean = false,
        running: Boolean = false,
        installable: Boolean = true,
        record: FeatureRecord? = null,
        probeThrows: Boolean = false,
    ) {
        val log: MutableList<String> = mutableListOf()
        val availability: FakeAvailabilitySource = FakeAvailabilitySource().apply {
            answer(
                OP_FEATURE,
                FeatureAvailability(
                    installable = installable,
                    artifactPresent = artifactPresent,
                    artifactVerified = artifactPresent,
                    running = running,
                ),
            )
            throwOnProbe = probeThrows
        }
        val store: RecordingStore = RecordingStore(
            record?.let { mapOf(OP_FEATURE to it) } ?: emptyMap(),
            log,
        )
        val installer: RecordingInstaller = RecordingInstaller(log)
        val starter: RecordingStarter = RecordingStarter(log)
        val listener: RecordingListener = RecordingListener(log)
        val manager: FeatureManager = FeatureManager(
            features = listOf(OP_FEATURE),
            store = store,
            availability = availability,
            installer = installer,
            starter = starter,
            executor = DirectExecutor(),
            listener = listener,
        )

        fun state(): FeatureInstallState = manager.snapshot().features.single().state
        fun record(): FeatureRecord = store.records.getValue(OP_FEATURE)
    }

    private fun installed(): Harness = Harness(
        artifactPresent = true,
        record = FeatureRecord(OP_FEATURE, FeatureInstallState.INSTALLED, 1L),
    )

    private fun ready(): Harness = Harness(
        artifactPresent = true,
        running = true,
        record = FeatureRecord(OP_FEATURE, FeatureInstallState.READY, 1L),
    )

    // ---- install / cancel ----

    @Test
    fun second_install_while_installing_joins_without_a_second_installer() {
        val harness = Harness()
        val first = harness.manager.install(OP_FEATURE) as FeatureOpResult.Accepted
        val second = harness.manager.install(OP_FEATURE) as FeatureOpResult.Joined
        assertEquals(first.attempt, second.attempt)
        assertEquals(1, harness.installer.attempts.size)
        assertEquals(FeatureInstallState.INSTALLING, harness.state())
    }

    @Test
    fun install_in_installed_is_noop() {
        val harness = installed()
        assertEquals(
            FeatureOpResult.NoOp(FeatureInstallState.INSTALLED),
            harness.manager.install(OP_FEATURE),
        )
    }

    @Test
    fun install_is_rejected_when_not_installable() {
        val harness = Harness(installable = false)
        assertEquals(
            FeatureOpResult.Rejected(FeatureRejectReason.NOT_INSTALLABLE),
            harness.manager.install(OP_FEATURE),
        )
        assertEquals(FeatureInstallState.ABSENT, harness.state())
    }

    @Test
    fun cancel_during_installing_preempts_bumps_the_epoch_and_cleans_up() {
        val harness = Harness()
        val first = harness.manager.install(OP_FEATURE) as FeatureOpResult.Accepted
        val cancelled = harness.manager.cancel(OP_FEATURE) as FeatureOpResult.Accepted
        assertTrue(cancelled.attempt.attemptEpoch > first.attempt.attemptEpoch)
        assertEquals(FeatureInstallState.CANCELLED, harness.state())
        assertEquals(listOf(OP_FEATURE), harness.installer.cleanups)
    }

    @Test
    fun throwing_cleanup_during_cancel_is_swallowed() {
        // cleanup() is best-effort: a throwing installer cleanup must not
        // escape cancel() or block the CANCELLED commit.
        val harness = Harness()
        harness.manager.install(OP_FEATURE)
        harness.installer.cleanupThrows = true
        val cancelled = harness.manager.cancel(OP_FEATURE) as FeatureOpResult.Accepted
        assertTrue(cancelled.attempt.attemptEpoch > 0L)
        assertEquals(FeatureInstallState.CANCELLED, harness.state())
        assertEquals(listOf(OP_FEATURE), harness.installer.cleanups)
    }

    @Test
    fun late_install_ok_after_cancel_is_dropped() {
        val harness = Harness()
        val first = harness.manager.install(OP_FEATURE) as FeatureOpResult.Accepted
        harness.manager.cancel(OP_FEATURE)
        harness.manager.onEvent(FeatureEvent.InstallOk(first.attempt))
        assertEquals(FeatureInstallState.CANCELLED, harness.state())
    }

    @Test
    fun late_install_ok_from_an_older_attempt_is_dropped_after_retry() {
        val harness = Harness()
        val first = harness.manager.install(OP_FEATURE) as FeatureOpResult.Accepted
        harness.manager.cancel(OP_FEATURE)
        val retry = harness.manager.install(OP_FEATURE) as FeatureOpResult.Accepted
        harness.manager.onEvent(FeatureEvent.InstallOk(first.attempt))
        harness.manager.onEvent(FeatureEvent.InstallErr(first.attempt, FeatureFailure.INSTALL_FAILED))
        assertEquals(FeatureInstallState.INSTALLING, harness.state())
        harness.manager.onEvent(FeatureEvent.InstallOk(retry.attempt))
        assertEquals(FeatureInstallState.INSTALLED, harness.state())
    }

    @Test
    fun current_install_ok_completes() {
        val harness = Harness()
        val attempt = (harness.manager.install(OP_FEATURE) as FeatureOpResult.Accepted).attempt
        harness.manager.onEvent(FeatureEvent.InstallOk(attempt))
        assertEquals(FeatureInstallState.INSTALLED, harness.state())
    }

    @Test
    fun install_error_maps_to_failed_with_its_reason() {
        val harness = Harness()
        val attempt = (harness.manager.install(OP_FEATURE) as FeatureOpResult.Accepted).attempt
        harness.manager.onEvent(FeatureEvent.InstallErr(attempt, FeatureFailure.INSTALL_FAILED))
        assertEquals(FeatureInstallState.FAILED, harness.state())
        assertEquals(FeatureFailure.INSTALL_FAILED, harness.record().lastFailure)
    }

    @Test
    fun throwing_installer_maps_to_failed_install_failed() {
        val harness = Harness()
        harness.installer.behavior = { _, _ -> throw IllegalStateException("install failure") }
        val result = harness.manager.install(OP_FEATURE)
        assertTrue(result is FeatureOpResult.Accepted)
        assertEquals(FeatureInstallState.FAILED, harness.state())
        assertEquals(FeatureFailure.INSTALL_FAILED, harness.record().lastFailure)
    }

    // ---- start / stop / disable ----

    @Test
    fun start_ok_becomes_ready() {
        val harness = installed()
        val attempt = (harness.manager.start(OP_FEATURE) as FeatureOpResult.Accepted).attempt
        harness.manager.onEvent(FeatureEvent.StartOk(attempt))
        assertEquals(FeatureInstallState.READY, harness.state())
    }

    @Test
    fun start_error_maps_to_failed_with_its_reason() {
        val harness = installed()
        val attempt = (harness.manager.start(OP_FEATURE) as FeatureOpResult.Accepted).attempt
        harness.manager.onEvent(FeatureEvent.StartErr(attempt, FeatureFailure.START_FAILED))
        assertEquals(FeatureInstallState.FAILED, harness.state())
        assertEquals(FeatureFailure.START_FAILED, harness.record().lastFailure)
    }

    @Test
    fun throwing_starter_maps_to_failed_start_failed() {
        val harness = installed()
        harness.starter.behavior = { _, _ -> throw IllegalStateException("start failure") }
        harness.manager.start(OP_FEATURE)
        assertEquals(FeatureInstallState.FAILED, harness.state())
        assertEquals(FeatureFailure.START_FAILED, harness.record().lastFailure)
    }

    @Test
    fun stop_during_starting_settles_to_installed_on_start_ok() {
        val harness = installed()
        val attempt = (harness.manager.start(OP_FEATURE) as FeatureOpResult.Accepted).attempt
        harness.manager.stop(OP_FEATURE)
        assertEquals(FeatureInstallState.STARTING, harness.state())
        harness.manager.onEvent(FeatureEvent.StartOk(attempt))
        assertEquals(FeatureInstallState.INSTALLED, harness.state())
        assertEquals(listOf(OP_FEATURE), harness.starter.stops)
    }

    @Test
    fun disable_during_starting_settles_to_disabled_on_start_ok() {
        val harness = installed()
        val attempt = (harness.manager.start(OP_FEATURE) as FeatureOpResult.Accepted).attempt
        harness.manager.disable(OP_FEATURE)
        assertEquals(FeatureInstallState.STARTING, harness.state())
        harness.manager.onEvent(FeatureEvent.StartOk(attempt))
        assertEquals(FeatureInstallState.DISABLED, harness.state())
        assertEquals(listOf(OP_FEATURE), harness.starter.stops)
    }

    @Test
    fun disable_wins_when_stop_and_disable_are_both_pending() {
        val harness = installed()
        val attempt = (harness.manager.start(OP_FEATURE) as FeatureOpResult.Accepted).attempt
        harness.manager.stop(OP_FEATURE)
        harness.manager.disable(OP_FEATURE)
        harness.manager.onEvent(FeatureEvent.StartOk(attempt))
        assertEquals(FeatureInstallState.DISABLED, harness.state())
    }

    @Test
    fun start_error_with_pending_stop_settles_to_installed() {
        val harness = installed()
        val attempt = (harness.manager.start(OP_FEATURE) as FeatureOpResult.Accepted).attempt
        harness.manager.stop(OP_FEATURE)
        harness.manager.onEvent(FeatureEvent.StartErr(attempt, FeatureFailure.START_FAILED))
        assertEquals(FeatureInstallState.INSTALLED, harness.state())
    }

    @Test
    fun disable_during_starting_settles_to_disabled_on_start_err() {
        // Design table: STARTING + StartErr with pendingDisable -> DISABLED
        // (not FAILED); the failure reason is still recorded.
        val harness = installed()
        val attempt = (harness.manager.start(OP_FEATURE) as FeatureOpResult.Accepted).attempt
        harness.manager.disable(OP_FEATURE)
        assertEquals(FeatureInstallState.STARTING, harness.state())
        harness.manager.onEvent(FeatureEvent.StartErr(attempt, FeatureFailure.START_FAILED))
        assertEquals(FeatureInstallState.DISABLED, harness.state())
        assertEquals(FeatureFailure.START_FAILED, harness.record().lastFailure)
        assertEquals(listOf(OP_FEATURE), harness.starter.stops)
    }

    @Test
    fun stale_start_ok_is_dropped() {
        val harness = installed()
        val attempt = (harness.manager.start(OP_FEATURE) as FeatureOpResult.Accepted).attempt
        harness.manager.disable(OP_FEATURE)
        harness.manager.onEvent(FeatureEvent.StartOk(attempt.copy(attemptEpoch = attempt.attemptEpoch + 1L)))
        assertEquals(FeatureInstallState.STARTING, harness.state())
        harness.manager.onEvent(FeatureEvent.StartOk(attempt))
        assertEquals(FeatureInstallState.DISABLED, harness.state())
    }

    @Test
    fun runtime_lost_in_ready_fails_and_requires_cleanup() {
        val harness = ready()
        val attempt = FeatureAttempt(OP_FEATURE, harness.record().attemptEpoch)
        harness.manager.onEvent(FeatureEvent.RuntimeLost(attempt, FeatureFailure.RUNTIME_LOST))
        assertEquals(FeatureInstallState.FAILED, harness.state())
        assertEquals(FeatureFailure.RUNTIME_LOST, harness.record().lastFailure)
        assertEquals(true, harness.record().cleanupRequired)
    }

    @Test
    fun stop_from_ready_stops_the_runtime() {
        val harness = ready()
        harness.manager.stop(OP_FEATURE)
        assertEquals(FeatureInstallState.INSTALLED, harness.state())
        assertEquals(listOf(OP_FEATURE), harness.starter.stops)
    }

    @Test
    fun throwing_stop_from_ready_marks_cleanup_required() {
        // stopRuntime() failure is durable: INSTALLED with cleanupRequired
        // persisted, so the next start tears down before starting again.
        val harness = ready()
        harness.starter.stopThrows = true
        harness.manager.stop(OP_FEATURE)
        assertEquals(FeatureInstallState.INSTALLED, harness.state())
        assertEquals(true, harness.record().cleanupRequired)
        assertEquals(listOf(OP_FEATURE), harness.starter.stops)
    }

    @Test
    fun disable_from_ready_stops_the_runtime() {
        val harness = ready()
        harness.manager.disable(OP_FEATURE)
        assertEquals(FeatureInstallState.DISABLED, harness.state())
        assertEquals(listOf(OP_FEATURE), harness.starter.stops)
    }

    @Test
    fun cleanup_required_is_torn_down_before_the_next_start() {
        // READY persisted but the runtime is gone: reconcile to INSTALLED + cleanup.
        val harness = Harness(
            artifactPresent = true,
            record = FeatureRecord(OP_FEATURE, FeatureInstallState.READY, 1L),
        )
        assertEquals(true, harness.record().cleanupRequired)
        harness.log.clear()
        harness.manager.start(OP_FEATURE)
        val stop = harness.log.indexOf("stop:${OP_FEATURE.name}")
        val start = harness.log.indexOf("start:3")
        assertTrue("teardown must precede start: ${harness.log}", stop in 0 until start)
        assertEquals(false, harness.record().cleanupRequired)
    }

    // ---- enable / uninstall ----

    @Test
    fun enable_restores_installed_only_when_the_artifact_is_present() {
        val harness = Harness(
            artifactPresent = true,
            record = FeatureRecord(OP_FEATURE, FeatureInstallState.DISABLED, 1L),
        )
        harness.manager.enable(OP_FEATURE)
        assertEquals(FeatureInstallState.INSTALLED, harness.state())
    }

    @Test
    fun enable_without_an_artifact_returns_to_absent() {
        val harness = Harness(
            record = FeatureRecord(OP_FEATURE, FeatureInstallState.DISABLED, 1L),
        )
        harness.manager.enable(OP_FEATURE)
        assertEquals(FeatureInstallState.ABSENT, harness.state())
    }

    @Test
    fun uninstall_clears_the_record_and_cleans_the_artifact() {
        val harness = Harness(
            artifactPresent = true,
            record = FeatureRecord(OP_FEATURE, FeatureInstallState.CANCELLED, 1L),
        )
        harness.manager.uninstall(OP_FEATURE)
        assertEquals(FeatureInstallState.ABSENT, harness.state())
        assertEquals(FeatureInstallState.ABSENT, harness.record().state)
        assertTrue(harness.installer.cleanups.contains(OP_FEATURE))
    }

    @Test
    fun pending_intent_is_flattened_into_the_persisted_state() {
        val harness = installed()
        harness.manager.start(OP_FEATURE)
        harness.manager.stop(OP_FEATURE)
        assertEquals(FeatureInstallState.INSTALLED, harness.record().state)
        harness.manager.disable(OP_FEATURE)
        assertEquals(FeatureInstallState.DISABLED, harness.record().state)
    }

    @Test
    fun start_after_a_failed_start_uses_a_new_epoch() {
        val harness = Harness(
            record = FeatureRecord(OP_FEATURE, FeatureInstallState.FAILED, 5L),
        )
        val first = (harness.manager.start(OP_FEATURE) as FeatureOpResult.Accepted).attempt
        harness.manager.onEvent(FeatureEvent.StartErr(first, FeatureFailure.START_FAILED))
        val second = (harness.manager.start(OP_FEATURE) as FeatureOpResult.Accepted).attempt
        assertTrue(second.attemptEpoch > first.attemptEpoch)
    }

    // ---- write-ahead and read model ----

    @Test
    fun write_ahead_persists_intent_before_installer_and_outcome_before_listener() {
        val harness = Harness()
        harness.log.clear()
        var report: ((FeatureEvent) -> Unit)? = null
        harness.installer.behavior = { _, callback -> report = callback }

        val accepted = harness.manager.install(OP_FEATURE) as FeatureOpResult.Accepted
        val attempt = accepted.attempt
        report!!.invoke(FeatureEvent.InstallOk(attempt))

        val intent = harness.log.indexOf("save:INSTALLING@${attempt.attemptEpoch}")
        val install = harness.log.indexOf("install:${attempt.attemptEpoch}")
        val outcome = harness.log.indexOf("save:INSTALLED@${attempt.attemptEpoch}")
        val notified = harness.log.indexOf("notify:INSTALLED")
        assertTrue("intent before installer: ${harness.log}", intent in 0 until install)
        assertTrue("installer before outcome: ${harness.log}", install < outcome)
        assertTrue("outcome before listener: ${harness.log}", outcome < notified)
    }

    @Test
    fun read_model_equals_a_fresh_recomputation() {
        val harness = installed()
        val availability = FeatureAvailability(
            installable = true,
            artifactPresent = true,
            artifactVerified = true,
        )
        assertEquals(
            FeatureReadModel(listOf(presentationOf(OP_FEATURE, FeatureInstallState.INSTALLED, availability))),
            harness.manager.snapshot(),
        )

        harness.manager.start(OP_FEATURE)
        assertEquals(
            FeatureReadModel(listOf(presentationOf(OP_FEATURE, FeatureInstallState.STARTING, availability))),
            harness.manager.snapshot(),
        )
    }

    @Test
    fun unmanaged_feature_is_rejected() {
        val harness = Harness()
        assertEquals(
            FeatureOpResult.Rejected(FeatureRejectReason.UNKNOWN_FEATURE),
            harness.manager.install(OptionalFeature.SMS_ROLE_PROOF),
        )
    }

    @Test
    fun a_throwing_probe_on_refresh_is_conservative() {
        val harness = Harness()
        harness.availability.throwOnProbe = true
        val model = harness.manager.refreshAvailability()
        assertEquals(AvailabilityDetail.PROBE_ERROR, model.features.single().availability.detail)
        assertEquals(FeatureInstallState.ABSENT, harness.state())
    }
}
