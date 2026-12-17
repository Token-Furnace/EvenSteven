package org.evensteven.feature

/**
 * Durable lifecycle state of one optional feature (issue #13).
 *
 * [INSTALLING] and [STARTING] are the only in-flight states: they are
 * persisted before their side effect, so a process death always leaves one of
 * them (or a terminal outcome), never a silent gap. [ABSENT] carries no user
 * intent; every other state does.
 */
enum class FeatureInstallState {
    ABSENT,
    INSTALLING,
    CANCELLED,
    INSTALLED,
    STARTING,
    READY,
    FAILED,
    DISABLED,
}

/**
 * Category-only failure cause persisted with a feature.
 *
 * Platform messages never cross into feature-api and there is no logging
 * channel here: a failure is represented by this enum in the durable record
 * and the derived read model, never by Android logging.
 */
enum class FeatureFailure {
    INSTALL_FAILED,
    START_FAILED,
    RUNTIME_LOST,

    /** Restart found INSTALLING persisted but no verified artifact. */
    INTERRUPTED_INSTALL,
}
