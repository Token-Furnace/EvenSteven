package org.evensteven.feature

/**
 * One durable feature record.
 *
 * Pending intent is never stored as separate flags: while STARTING,
 * pendingStop is flattened to [FeatureInstallState.INSTALLED] and
 * pendingDisable to [FeatureInstallState.DISABLED] before saving, so a crash
 * cannot bring back a runtime the user asked to stop.
 */
data class FeatureRecord(
    val feature: OptionalFeature,
    val state: FeatureInstallState,
    val attemptEpoch: Long,
    val lastFailure: FeatureFailure? = null,
    /** A previous runtime may need teardown before the next start. */
    val cleanupRequired: Boolean = false,
)

/**
 * Write-ahead persistence contract, implemented by the platform adapter.
 *
 * FeatureManager saves intent ([FeatureInstallState.INSTALLING] /
 * [FeatureInstallState.STARTING]) before the side effect and the outcome
 * before notifying listeners. [FeatureInstallState.ABSENT] is saved as a
 * record too (a tombstone), so [FeatureRecord.attemptEpoch] stays monotonic
 * across uninstall, an INTERRUPTED_INSTALL cause survives, and a leftover
 * artifact is cleaned instead of being adopted on the next restart.
 */
interface FeatureStateStore {
    fun load(feature: OptionalFeature): FeatureRecord?
    fun save(record: FeatureRecord)
}
