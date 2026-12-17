package org.evensteven.feature

/**
 * Runtime owner for optional features (issue #13).
 *
 * An eight-state durable machine over [FeatureInstallState]: install/cancel/
 * start/stop/disable/enable/uninstall are serialized through the injected
 * [SerialExecutor], and every transition is written through [FeatureStateStore]
 * before its side effect and before listeners observe it (write-ahead).
 *
 * Invariants:
 * - at most one in-flight side effect per feature: install in INSTALLING and
 *   start in STARTING join the existing attempt instead of spawning another;
 * - cancel during INSTALLING is the only preemption: it bumps the epoch,
 *   commits CANCELLED and cleans up best-effort;
 * - stop/disable during STARTING are recorded as pending intent, flattened
 *   into the persisted state, and applied when the start settles;
 * - every [FeatureAttempt] carries the persisted monotonic epoch; a callback
 *   with a stale epoch is dropped;
 * - installer/starter exceptions become FAILED with a category-only
 *   [FeatureFailure], never propagate.
 *
 * There is no logging channel in feature-api and none is introduced here:
 * failures live in durable state and the derived read model, never in
 * android.util.Log (this class has no Android imports).
 *
 * Construction performs restart reconciliation: one availability probe per
 * feature ([FeatureAvailabilitySource.snapshot]), the per-persisted-state
 * table, an epoch bump, and a persist-before-publish. READY is never restored
 * from persistence alone; a crash during INSTALLING becomes INSTALLED only
 * with a verified artifact, otherwise ABSENT with
 * [FeatureFailure.INTERRUPTED_INSTALL]; a dead runtime leaves
 * [FeatureRecord.cleanupRequired] so the next start tears down first.
 */
class FeatureManager(
    features: Collection<OptionalFeature>,
    private val store: FeatureStateStore,
    private val availability: FeatureAvailabilitySource,
    private val installer: FeatureInstaller,
    private val starter: FeatureStarter,
    private val executor: SerialExecutor,
    private val listener: FeatureListener? = null,
) {
    private class Slot(
        val feature: OptionalFeature,
        var state: FeatureInstallState,
        var attemptEpoch: Long,
        var lastFailure: FeatureFailure?,
        var cleanupRequired: Boolean,
        var availability: FeatureAvailability,
    ) {
        var pendingStop: Boolean = false
        var pendingDisable: Boolean = false
    }

    private val slots: LinkedHashMap<OptionalFeature, Slot> =
        LinkedHashMap<OptionalFeature, Slot>().apply {
            features.distinct().forEach { feature ->
                put(
                    feature,
                    Slot(
                        feature = feature,
                        state = FeatureInstallState.ABSENT,
                        attemptEpoch = 0L,
                        lastFailure = null,
                        cleanupRequired = false,
                        availability = FeatureAvailability.UNKNOWN,
                    ),
                )
            }
        }

    @Volatile
    private var published: FeatureReadModel = FeatureReadModel(emptyList())

    init {
        executor.call { reconcile() }
    }

    /** Latest derived snapshot; never probes and never mutates. */
    fun snapshot(): FeatureReadModel = published

    /** Re-probes availability for every feature and republishes the read model. */
    fun refreshAvailability(): FeatureReadModel = executor.call {
        slots.values.forEach { slot -> slot.availability = probe(slot.feature) }
        publish()
        published
    }

    fun install(feature: OptionalFeature): FeatureOpResult =
        executor.call { operate(feature, FeatureOperation.INSTALL) }

    fun cancel(feature: OptionalFeature): FeatureOpResult =
        executor.call { operate(feature, FeatureOperation.CANCEL) }

    fun start(feature: OptionalFeature): FeatureOpResult =
        executor.call { operate(feature, FeatureOperation.START) }

    fun stop(feature: OptionalFeature): FeatureOpResult =
        executor.call { operate(feature, FeatureOperation.STOP) }

    fun disable(feature: OptionalFeature): FeatureOpResult =
        executor.call { operate(feature, FeatureOperation.DISABLE) }

    fun enable(feature: OptionalFeature): FeatureOpResult =
        executor.call { operate(feature, FeatureOperation.ENABLE) }

    fun uninstall(feature: OptionalFeature): FeatureOpResult =
        executor.call { operate(feature, FeatureOperation.UNINSTALL) }

    /** Completion entry point; callbacks carrying a stale epoch are dropped. */
    fun onEvent(event: FeatureEvent) {
        executor.call { handleEvent(event) }
    }

    // ---- restart reconciliation ----

    private fun reconcile() {
        slots.values.forEach { slot ->
            val record = store.load(slot.feature)
            val probe = probe(slot.feature)
            slot.availability = probe
            // Bump so callbacks from the dead process (or a stale executor task) drop.
            slot.attemptEpoch = (record?.attemptEpoch ?: 0L) + 1L
            slot.lastFailure = record?.lastFailure
            slot.cleanupRequired = record?.cleanupRequired ?: false
            slot.pendingStop = false
            slot.pendingDisable = false

            when (record?.state) {
                null ->
                    slot.state =
                        if (probe.artifactPresent) FeatureInstallState.INSTALLED
                        else FeatureInstallState.ABSENT

                FeatureInstallState.ABSENT -> {
                    // Tombstone: an explicit uninstall (or enable-to-absent) must
                    // not resurrect through orphan adoption after a crash. Clean
                    // any leftover artifact instead; only a missing record adopts.
                    if (probe.artifactPresent) cleanup(slot.feature)
                    slot.state = FeatureInstallState.ABSENT
                }

                FeatureInstallState.INSTALLING ->
                    if (probe.artifactVerified) {
                        // Crash never resumes install; a verified artifact is adopted.
                        slot.state = FeatureInstallState.INSTALLED
                    } else {
                        // Clean before persisting ABSENT: a leftover partial artifact
                        // must not be adopted as INSTALLED by the next reconciliation.
                        if (probe.artifactPresent) cleanup(slot.feature)
                        slot.state = FeatureInstallState.ABSENT
                        slot.lastFailure = FeatureFailure.INTERRUPTED_INSTALL
                    }

                FeatureInstallState.CANCELLED -> {
                    if (probe.artifactPresent) cleanup(slot.feature)
                    slot.state = FeatureInstallState.CANCELLED
                }

                FeatureInstallState.INSTALLED ->
                    slot.state =
                        if (probe.artifactPresent) FeatureInstallState.INSTALLED
                        else FeatureInstallState.ABSENT

                FeatureInstallState.STARTING ->
                    if (probe.running) {
                        // The external runtime survived process death.
                        slot.state = FeatureInstallState.READY
                        slot.cleanupRequired = false
                    } else {
                        // Runtime is dead; cleanup-before-start required.
                        slot.state = FeatureInstallState.INSTALLED
                        slot.cleanupRequired = true
                    }

                FeatureInstallState.READY ->
                    if (probe.running) {
                        slot.state = FeatureInstallState.READY
                        slot.cleanupRequired = false
                    } else {
                        // Never stay READY on faith.
                        slot.state = FeatureInstallState.INSTALLED
                        slot.cleanupRequired = true
                    }

                FeatureInstallState.FAILED -> slot.state = FeatureInstallState.FAILED

                FeatureInstallState.DISABLED -> {
                    slot.state = FeatureInstallState.DISABLED
                    // Never auto-start; stop a runtime that survived anyway.
                    if (probe.running) slot.cleanupRequired = !stopRuntime(slot.feature)
                }
            }
            // The reconciled state is persisted before it is published.
            persist(slot)
        }
        publish(notify = false)
    }

    private fun probe(feature: OptionalFeature): FeatureAvailability =
        try {
            availability.snapshot(feature)
        } catch (failure: Throwable) {
            // The contract says never throw; stay conservative anyway.
            FeatureAvailability.UNKNOWN
        }

    // ---- operations ----

    private fun operate(feature: OptionalFeature, operation: FeatureOperation): FeatureOpResult {
        val slot = slots[feature]
            ?: return FeatureOpResult.Rejected(FeatureRejectReason.UNKNOWN_FEATURE)
        return when (val decision = decide(slot.state, operation, slot.availability.installable)) {
            FeatureDecision.BeginInstall -> beginInstall(slot)
            FeatureDecision.BeginStart -> beginStart(slot)
            FeatureDecision.Join -> FeatureOpResult.Joined(attemptOf(slot))
            FeatureDecision.PreemptInstall -> preemptInstall(slot)
            FeatureDecision.PendingStop -> {
                slot.pendingStop = true
                persist(slot)
                publish()
                FeatureOpResult.Accepted(attemptOf(slot))
            }
            FeatureDecision.PendingDisable -> {
                slot.pendingDisable = true
                persist(slot)
                publish()
                FeatureOpResult.Accepted(attemptOf(slot))
            }
            is FeatureDecision.Stop -> {
                stopAndMove(slot, decision.to)
                FeatureOpResult.Accepted(attemptOf(slot))
            }
            is FeatureDecision.Move -> {
                move(slot, decision.to)
                FeatureOpResult.Accepted(attemptOf(slot))
            }
            FeatureDecision.Enable -> {
                enable(slot)
                FeatureOpResult.Accepted(attemptOf(slot))
            }
            FeatureDecision.Uninstall -> {
                uninstall(slot)
                FeatureOpResult.Accepted(attemptOf(slot))
            }
            FeatureDecision.NoOp -> FeatureOpResult.NoOp(slot.state)
            is FeatureDecision.Reject -> FeatureOpResult.Rejected(decision.reason)
        }
    }

    private fun beginInstall(slot: Slot): FeatureOpResult {
        slot.attemptEpoch += 1L
        slot.state = FeatureInstallState.INSTALLING
        slot.pendingStop = false
        slot.pendingDisable = false
        slot.lastFailure = null
        // Write-ahead: INSTALLING is durable before the installer runs.
        persist(slot)
        val attempt = attemptOf(slot)
        try {
            installer.install(attempt) { event -> onEvent(event) }
        } catch (failure: Throwable) {
            onEvent(FeatureEvent.InstallErr(attempt, FeatureFailure.INSTALL_FAILED))
        }
        publish()
        return FeatureOpResult.Accepted(attempt)
    }

    private fun preemptInstall(slot: Slot): FeatureOpResult {
        // Sole preemption: a late InstallOk now carries a stale epoch.
        slot.attemptEpoch += 1L
        slot.state = FeatureInstallState.CANCELLED
        slot.pendingStop = false
        slot.pendingDisable = false
        persist(slot)
        cleanup(slot.feature)
        publish()
        return FeatureOpResult.Accepted(attemptOf(slot))
    }

    private fun beginStart(slot: Slot): FeatureOpResult {
        if (slot.cleanupRequired) {
            // Teardown-before-start; a failure stays marked, never logged.
            slot.cleanupRequired = !stopRuntime(slot.feature)
        }
        slot.attemptEpoch += 1L
        slot.state = FeatureInstallState.STARTING
        slot.pendingStop = false
        slot.pendingDisable = false
        slot.lastFailure = null
        // Write-ahead: STARTING is durable before the starter runs.
        persist(slot)
        val attempt = attemptOf(slot)
        try {
            starter.start(attempt) { event -> onEvent(event) }
        } catch (failure: Throwable) {
            onEvent(FeatureEvent.StartErr(attempt, FeatureFailure.START_FAILED))
        }
        publish()
        return FeatureOpResult.Accepted(attempt)
    }

    private fun move(slot: Slot, to: FeatureInstallState) {
        slot.state = to
        slot.pendingStop = false
        slot.pendingDisable = false
        persist(slot)
        publish()
    }

    private fun stopAndMove(slot: Slot, to: FeatureInstallState) {
        // "stop then preference off": the runtime is torn down before the final state.
        slot.cleanupRequired = !stopRuntime(slot.feature)
        slot.state = to
        slot.pendingStop = false
        slot.pendingDisable = false
        persist(slot)
        publish()
    }

    private fun enable(slot: Slot) {
        slot.state =
            if (slot.availability.artifactPresent) FeatureInstallState.INSTALLED
            else FeatureInstallState.ABSENT
        slot.lastFailure = null
        persist(slot)
        publish()
    }

    private fun uninstall(slot: Slot) {
        slot.state = FeatureInstallState.ABSENT
        slot.pendingStop = false
        slot.pendingDisable = false
        slot.lastFailure = null
        slot.cleanupRequired = false
        persist(slot)
        cleanup(slot.feature)
        publish()
    }

    // ---- completions ----

    private fun handleEvent(event: FeatureEvent) {
        val slot = slots[event.attempt.feature] ?: return
        // Stale epoch: a callback from a cancelled/retried/dead attempt.
        if (event.attempt.attemptEpoch != slot.attemptEpoch) return
        when (event) {
            is FeatureEvent.InstallOk ->
                if (slot.state == FeatureInstallState.INSTALLING) {
                    slot.state = FeatureInstallState.INSTALLED
                    persist(slot)
                    publish()
                }

            is FeatureEvent.InstallErr ->
                if (slot.state == FeatureInstallState.INSTALLING) {
                    slot.state = FeatureInstallState.FAILED
                    slot.lastFailure = event.reason
                    persist(slot)
                    publish()
                }

            is FeatureEvent.StartOk ->
                if (slot.state == FeatureInstallState.STARTING) {
                    settleStart(slot, success = true, reason = null)
                }

            is FeatureEvent.StartErr ->
                if (slot.state == FeatureInstallState.STARTING) {
                    settleStart(slot, success = false, reason = event.reason)
                }

            is FeatureEvent.RuntimeLost ->
                if (slot.state == FeatureInstallState.READY) {
                    slot.state = FeatureInstallState.FAILED
                    slot.lastFailure = event.reason
                    // A lost runtime may leave resources behind; next start tears down.
                    slot.cleanupRequired = true
                    persist(slot)
                    publish()
                }
        }
    }

    private fun settleStart(slot: Slot, success: Boolean, reason: FeatureFailure?) {
        val pendingDisable = slot.pendingDisable
        val pendingStop = slot.pendingStop
        slot.pendingStop = false
        slot.pendingDisable = false
        slot.lastFailure = if (success) null else reason
        when {
            // disable wins when both pending flags are set.
            pendingDisable -> {
                slot.cleanupRequired = !stopRuntime(slot.feature)
                slot.state = FeatureInstallState.DISABLED
            }
            pendingStop -> {
                slot.cleanupRequired = !stopRuntime(slot.feature)
                slot.state = FeatureInstallState.INSTALLED
            }
            success -> {
                slot.state = FeatureInstallState.READY
                slot.cleanupRequired = false
            }
            else -> slot.state = FeatureInstallState.FAILED
        }
        persist(slot)
        publish()
    }

    // ---- persistence and presentation ----

    private fun attemptOf(slot: Slot): FeatureAttempt =
        FeatureAttempt(slot.feature, slot.attemptEpoch)

    /**
     * Pending intent is flattened into the durable state, never stored as flags.
     */
    private fun persistedState(slot: Slot): FeatureInstallState = when {
        slot.state == FeatureInstallState.STARTING && slot.pendingDisable ->
            FeatureInstallState.DISABLED
        slot.state == FeatureInstallState.STARTING && slot.pendingStop ->
            FeatureInstallState.INSTALLED
        else -> slot.state
    }

    private fun persist(slot: Slot) {
        store.save(
            FeatureRecord(
                feature = slot.feature,
                state = persistedState(slot),
                attemptEpoch = slot.attemptEpoch,
                lastFailure = slot.lastFailure,
                cleanupRequired = slot.cleanupRequired,
            ),
        )
    }

    private fun publish(notify: Boolean = true) {
        val next = FeatureReadModel(
            slots.values.map { slot ->
                presentationOf(slot.feature, slot.state, slot.availability, slot.lastFailure)
            },
        )
        val changed = next != published
        published = next
        if (notify && changed) {
            try {
                listener?.onFeatureChanged(next)
            } catch (failure: Throwable) {
                // A presentation listener must not corrupt durable state.
            }
        }
    }

    private fun cleanup(feature: OptionalFeature) {
        try {
            installer.cleanup(feature)
        } catch (failure: Throwable) {
            // Best effort; there is no logging channel in feature-api.
        }
    }

    private fun stopRuntime(feature: OptionalFeature): Boolean =
        try {
            starter.stop(feature)
            true
        } catch (failure: Throwable) {
            false
        }
}
