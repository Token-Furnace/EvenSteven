package org.evensteven.feature

/**
 * Serial execution boundary for one feature set.
 *
 * [call] runs [task] in the feature set's serial context and returns its
 * result; two tasks never run concurrently. Implementations must run [task]
 * inline when called re-entrantly from the serial context (a completion
 * reported synchronously by an installer), and must hand control back only
 * after the task completed so FeatureManager can return the operation result.
 * Tests use a direct executor that simply runs the task.
 */
interface SerialExecutor {
    fun <T> call(task: () -> T): T
}

/**
 * Starts install work for one attempt.
 *
 * Called on the serial context and must not block: report completion later
 * through [report]. Exceptions thrown here become [FeatureEvent.InstallErr]
 * in FeatureManager, never propagate to the caller.
 */
interface FeatureInstaller {
    fun install(attempt: FeatureAttempt, report: (FeatureEvent) -> Unit)

    /** Best-effort artifact removal. FeatureManager guards it; must not throw. */
    fun cleanup(feature: OptionalFeature) {}
}

/** Starts runtime work for one attempt; the counterpart of [FeatureInstaller]. */
interface FeatureStarter {
    fun start(attempt: FeatureAttempt, report: (FeatureEvent) -> Unit)

    /** Best-effort runtime teardown. FeatureManager guards it; must not throw. */
    fun stop(feature: OptionalFeature) {}
}
