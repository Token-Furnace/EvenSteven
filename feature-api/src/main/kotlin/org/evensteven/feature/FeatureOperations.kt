package org.evensteven.feature

/**
 * Tags one in-flight install/start attempt.
 *
 * The epoch is monotonic and persisted. A completion carrying an older epoch
 * than the feature's current one is dropped, so a late callback can never
 * resurrect a cancelled or retried feature.
 */
data class FeatureAttempt(
    val feature: OptionalFeature,
    val attemptEpoch: Long,
)

/** User operation names; the transition table lives in FeatureTransition.kt. */
enum class FeatureOperation {
    INSTALL,
    CANCEL,
    START,
    STOP,
    DISABLE,
    ENABLE,
    UNINSTALL,
}

/** Category-only reason an operation was rejected. */
enum class FeatureRejectReason {
    /** Build-time or runtime availability says install is not possible. */
    NOT_INSTALLABLE,

    /** The (state, operation) pair is not in the transition table. */
    INVALID_STATE,

    /** The feature is not owned by this manager. */
    UNKNOWN_FEATURE,
}

/**
 * Immediate answer to an operation. The operation itself is durable work;
 * completion is observed through [FeatureEvent] and the listener.
 */
sealed interface FeatureOpResult {
    /** The operation committed and may have begun a side effect. */
    data class Accepted(val attempt: FeatureAttempt) : FeatureOpResult

    /** An identical attempt is already in flight; nothing new was started. */
    data class Joined(val attempt: FeatureAttempt) : FeatureOpResult

    /** The operation is lawful in this state but changes nothing. */
    data class NoOp(val state: FeatureInstallState) : FeatureOpResult

    data class Rejected(val reason: FeatureRejectReason) : FeatureOpResult
}

/** Completion callbacks reported by [FeatureInstaller] and [FeatureStarter]. */
sealed interface FeatureEvent {
    val attempt: FeatureAttempt

    data class InstallOk(override val attempt: FeatureAttempt) : FeatureEvent

    data class InstallErr(
        override val attempt: FeatureAttempt,
        val reason: FeatureFailure,
    ) : FeatureEvent

    data class StartOk(override val attempt: FeatureAttempt) : FeatureEvent

    data class StartErr(
        override val attempt: FeatureAttempt,
        val reason: FeatureFailure,
    ) : FeatureEvent

    data class RuntimeLost(
        override val attempt: FeatureAttempt,
        val reason: FeatureFailure,
    ) : FeatureEvent
}
