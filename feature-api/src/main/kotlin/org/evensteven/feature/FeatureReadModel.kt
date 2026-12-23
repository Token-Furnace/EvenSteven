package org.evensteven.feature

/** User actions that are lawful and meaningful in a state. */
enum class FeatureAction {
    INSTALL,
    CANCEL,
    START,
    STOP,
    ENABLE,
    DISABLE,
    UNINSTALL,
}

/** Stable label key (#20 slice 2): app-side resolver maps [labelKey] to the localized string resource. */
val FeatureAction.labelKey: String get() = name

/** Presentation status: exactly the committed [FeatureInstallState]. */
enum class FeatureStatus {
    ABSENT,
    INSTALLING,
    CANCELLED,
    INSTALLED,
    STARTING,
    READY,
    FAILED,
    DISABLED,
}

/** One Settings row, derived from committed state plus the last probe. */
data class FeaturePresentation(
    val feature: OptionalFeature,
    val state: FeatureInstallState,
    val availability: FeatureAvailability,
    val status: FeatureStatus,
    val actions: Set<FeatureAction>,
    val busy: Boolean,
    /**
     * Persisted failure cause (for example INTERRUPTED_INSTALL after a crash
     * during INSTALLING). Defaulted so the design's six-field row shape still
     * constructs as-is.
     */
    val lastFailure: FeatureFailure? = null,
)

/** Immutable Settings snapshot; nothing in it is stored separately. */
data class FeatureReadModel(val features: List<FeaturePresentation>)

/** Observes committed changes; called on the feature set's serial context. */
fun interface FeatureListener {
    fun onFeatureChanged(model: FeatureReadModel)
}

/** Maps a committed state to its presentation status (no availability input). */
fun statusOf(state: FeatureInstallState): FeatureStatus = when (state) {
    FeatureInstallState.ABSENT -> FeatureStatus.ABSENT
    FeatureInstallState.INSTALLING -> FeatureStatus.INSTALLING
    FeatureInstallState.CANCELLED -> FeatureStatus.CANCELLED
    FeatureInstallState.INSTALLED -> FeatureStatus.INSTALLED
    FeatureInstallState.STARTING -> FeatureStatus.STARTING
    FeatureInstallState.READY -> FeatureStatus.READY
    FeatureInstallState.FAILED -> FeatureStatus.FAILED
    FeatureInstallState.DISABLED -> FeatureStatus.DISABLED
}

/**
 * Actions shown for a state. NoOp and Rejected pairs are omitted, so the set
 * is exactly what a user can meaningfully invoke.
 */
fun actionsOf(
    state: FeatureInstallState,
    availability: FeatureAvailability,
): Set<FeatureAction> = buildSet {
    when (state) {
        FeatureInstallState.ABSENT -> {
            if (availability.installable) add(FeatureAction.INSTALL)
            add(FeatureAction.DISABLE)
        }
        FeatureInstallState.INSTALLING -> add(FeatureAction.CANCEL)
        FeatureInstallState.CANCELLED -> {
            if (availability.installable) add(FeatureAction.INSTALL)
            add(FeatureAction.UNINSTALL)
            add(FeatureAction.DISABLE)
        }
        FeatureInstallState.INSTALLED -> {
            add(FeatureAction.START)
            add(FeatureAction.DISABLE)
            add(FeatureAction.UNINSTALL)
        }
        FeatureInstallState.STARTING -> {
            add(FeatureAction.STOP)
            add(FeatureAction.DISABLE)
        }
        FeatureInstallState.READY -> {
            add(FeatureAction.STOP)
            add(FeatureAction.DISABLE)
        }
        FeatureInstallState.FAILED -> {
            if (availability.installable) add(FeatureAction.INSTALL)
            add(FeatureAction.START)
            add(FeatureAction.UNINSTALL)
            add(FeatureAction.DISABLE)
        }
        FeatureInstallState.DISABLED -> {
            add(FeatureAction.ENABLE)
            add(FeatureAction.UNINSTALL)
        }
    }
}

/** Derives one row; FeatureManager stores no presentation state itself. */
fun presentationOf(
    feature: OptionalFeature,
    state: FeatureInstallState,
    availability: FeatureAvailability,
    lastFailure: FeatureFailure? = null,
): FeaturePresentation = FeaturePresentation(
    feature = feature,
    state = state,
    availability = availability,
    status = statusOf(state),
    actions = actionsOf(state, availability),
    busy = state == FeatureInstallState.INSTALLING || state == FeatureInstallState.STARTING,
    lastFailure = lastFailure,
)
