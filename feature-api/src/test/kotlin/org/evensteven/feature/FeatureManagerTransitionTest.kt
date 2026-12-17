package org.evensteven.feature

import org.junit.Assert.assertEquals
import org.junit.Test

private val TRANSITION_FEATURE: OptionalFeature = OptionalFeature.AMR_CODEC

/**
 * Full transition table (design heading 3): every (state, operation) pair,
 * including the default-reject rows. Expected outcomes are written out
 * independently of the production [decide] function.
 */
class FeatureManagerTransitionTest {

    private enum class Kind { ACCEPTED, JOINED, NOOP, REJECTED }

    private data class Expected(val kind: Kind, val next: FeatureInstallState)

    private class Seeded(
        val manager: FeatureManager,
        val installer: RecordingInstaller,
        val attempt: FeatureAttempt?,
    )

    @Test
    fun every_state_and_operation_pair_matches_the_table() {
        for (state in FeatureInstallState.entries) {
            for (operation in FeatureOperation.entries) {
                val case = seeded(state)
                val result = invoke(case.manager, operation)
                val expected = expected(state, operation)
                val context = "$state + $operation"

                val actualKind = when (result) {
                    is FeatureOpResult.Accepted -> Kind.ACCEPTED
                    is FeatureOpResult.Joined -> Kind.JOINED
                    is FeatureOpResult.NoOp -> Kind.NOOP
                    is FeatureOpResult.Rejected -> Kind.REJECTED
                }
                assertEquals("$context result kind", expected.kind, actualKind)
                assertEquals(
                    "$context next state",
                    expected.next,
                    case.manager.snapshot().features.single().state,
                )
                if (expected.kind == Kind.JOINED) {
                    assertEquals(
                        "$context joins the same attempt",
                        case.attempt,
                        (result as FeatureOpResult.Joined).attempt,
                    )
                }
            }
        }
    }

    private fun invoke(manager: FeatureManager, operation: FeatureOperation): FeatureOpResult =
        when (operation) {
            FeatureOperation.INSTALL -> manager.install(TRANSITION_FEATURE)
            FeatureOperation.CANCEL -> manager.cancel(TRANSITION_FEATURE)
            FeatureOperation.START -> manager.start(TRANSITION_FEATURE)
            FeatureOperation.STOP -> manager.stop(TRANSITION_FEATURE)
            FeatureOperation.DISABLE -> manager.disable(TRANSITION_FEATURE)
            FeatureOperation.ENABLE -> manager.enable(TRANSITION_FEATURE)
            FeatureOperation.UNINSTALL -> manager.uninstall(TRANSITION_FEATURE)
        }

    private fun seeded(state: FeatureInstallState): Seeded {
        val availability = FakeAvailabilitySource().apply {
            answer(
                TRANSITION_FEATURE,
                FeatureAvailability(
                    installable = true,
                    artifactPresent = state != FeatureInstallState.ABSENT &&
                        state != FeatureInstallState.CANCELLED &&
                        state != FeatureInstallState.FAILED &&
                        state != FeatureInstallState.INSTALLING,
                    artifactVerified = state != FeatureInstallState.ABSENT &&
                        state != FeatureInstallState.CANCELLED &&
                        state != FeatureInstallState.FAILED &&
                        state != FeatureInstallState.INSTALLING,
                    running = state == FeatureInstallState.READY,
                ),
            )
        }
        val record = when (state) {
            FeatureInstallState.ABSENT -> null
            FeatureInstallState.INSTALLING ->
                // Persisted INSTALLING never survives reconciliation (crash ->
                // INSTALLED/ABSENT); seed via ABSENT + a real install() below.
                null
            FeatureInstallState.CANCELLED ->
                FeatureRecord(TRANSITION_FEATURE, FeatureInstallState.CANCELLED, 3L)
            FeatureInstallState.INSTALLED ->
                FeatureRecord(TRANSITION_FEATURE, FeatureInstallState.INSTALLED, 3L)
            FeatureInstallState.STARTING ->
                FeatureRecord(TRANSITION_FEATURE, FeatureInstallState.INSTALLED, 3L)
            FeatureInstallState.READY ->
                FeatureRecord(TRANSITION_FEATURE, FeatureInstallState.READY, 3L)
            FeatureInstallState.FAILED ->
                FeatureRecord(TRANSITION_FEATURE, FeatureInstallState.FAILED, 3L)
            FeatureInstallState.DISABLED ->
                FeatureRecord(TRANSITION_FEATURE, FeatureInstallState.DISABLED, 3L)
        }
        val store = RecordingStore(record?.let { mapOf(TRANSITION_FEATURE to it) } ?: emptyMap())
        val installer = RecordingInstaller()
        val starter = RecordingStarter()
        val manager = FeatureManager(
            features = listOf(TRANSITION_FEATURE),
            store = store,
            availability = availability,
            installer = installer,
            starter = starter,
            executor = DirectExecutor(),
        )
        val attempt = when (state) {
            FeatureInstallState.INSTALLING ->
                (manager.install(TRANSITION_FEATURE) as FeatureOpResult.Accepted).attempt
            FeatureInstallState.STARTING ->
                (manager.start(TRANSITION_FEATURE) as FeatureOpResult.Accepted).attempt
            else -> null
        }
        return Seeded(manager, installer, attempt)
    }

    private fun expected(state: FeatureInstallState, operation: FeatureOperation): Expected =
        when (state) {
            FeatureInstallState.ABSENT -> when (operation) {
                FeatureOperation.INSTALL -> Expected(Kind.ACCEPTED, FeatureInstallState.INSTALLING)
                FeatureOperation.CANCEL -> Expected(Kind.NOOP, FeatureInstallState.ABSENT)
                FeatureOperation.DISABLE -> Expected(Kind.ACCEPTED, FeatureInstallState.DISABLED)
                FeatureOperation.UNINSTALL -> Expected(Kind.NOOP, FeatureInstallState.ABSENT)
                else -> Expected(Kind.REJECTED, FeatureInstallState.ABSENT)
            }
            FeatureInstallState.INSTALLING -> when (operation) {
                FeatureOperation.INSTALL -> Expected(Kind.JOINED, FeatureInstallState.INSTALLING)
                FeatureOperation.CANCEL -> Expected(Kind.ACCEPTED, FeatureInstallState.CANCELLED)
                else -> Expected(Kind.REJECTED, FeatureInstallState.INSTALLING)
            }
            FeatureInstallState.CANCELLED -> when (operation) {
                FeatureOperation.INSTALL -> Expected(Kind.ACCEPTED, FeatureInstallState.INSTALLING)
                FeatureOperation.CANCEL -> Expected(Kind.NOOP, FeatureInstallState.CANCELLED)
                FeatureOperation.DISABLE -> Expected(Kind.ACCEPTED, FeatureInstallState.DISABLED)
                FeatureOperation.UNINSTALL -> Expected(Kind.ACCEPTED, FeatureInstallState.ABSENT)
                else -> Expected(Kind.REJECTED, FeatureInstallState.CANCELLED)
            }
            FeatureInstallState.INSTALLED -> when (operation) {
                FeatureOperation.START -> Expected(Kind.ACCEPTED, FeatureInstallState.STARTING)
                FeatureOperation.DISABLE -> Expected(Kind.ACCEPTED, FeatureInstallState.DISABLED)
                FeatureOperation.UNINSTALL -> Expected(Kind.ACCEPTED, FeatureInstallState.ABSENT)
                FeatureOperation.INSTALL,
                FeatureOperation.CANCEL,
                FeatureOperation.STOP,
                FeatureOperation.ENABLE -> Expected(Kind.NOOP, FeatureInstallState.INSTALLED)
            }
            FeatureInstallState.STARTING -> when (operation) {
                FeatureOperation.START -> Expected(Kind.JOINED, FeatureInstallState.STARTING)
                FeatureOperation.STOP -> Expected(Kind.ACCEPTED, FeatureInstallState.STARTING)
                FeatureOperation.DISABLE -> Expected(Kind.ACCEPTED, FeatureInstallState.STARTING)
                else -> Expected(Kind.REJECTED, FeatureInstallState.STARTING)
            }
            FeatureInstallState.READY -> when (operation) {
                FeatureOperation.STOP -> Expected(Kind.ACCEPTED, FeatureInstallState.INSTALLED)
                FeatureOperation.DISABLE -> Expected(Kind.ACCEPTED, FeatureInstallState.DISABLED)
                FeatureOperation.INSTALL,
                FeatureOperation.START,
                FeatureOperation.ENABLE -> Expected(Kind.NOOP, FeatureInstallState.READY)
                else -> Expected(Kind.REJECTED, FeatureInstallState.READY)
            }
            FeatureInstallState.FAILED -> when (operation) {
                FeatureOperation.INSTALL -> Expected(Kind.ACCEPTED, FeatureInstallState.INSTALLING)
                FeatureOperation.START -> Expected(Kind.ACCEPTED, FeatureInstallState.STARTING)
                FeatureOperation.DISABLE -> Expected(Kind.ACCEPTED, FeatureInstallState.DISABLED)
                FeatureOperation.UNINSTALL -> Expected(Kind.ACCEPTED, FeatureInstallState.ABSENT)
                else -> Expected(Kind.REJECTED, FeatureInstallState.FAILED)
            }
            FeatureInstallState.DISABLED -> when (operation) {
                FeatureOperation.ENABLE -> Expected(Kind.ACCEPTED, FeatureInstallState.INSTALLED)
                FeatureOperation.UNINSTALL -> Expected(Kind.ACCEPTED, FeatureInstallState.ABSENT)
                FeatureOperation.DISABLE -> Expected(Kind.NOOP, FeatureInstallState.DISABLED)
                else -> Expected(Kind.REJECTED, FeatureInstallState.DISABLED)
            }
        }
}
