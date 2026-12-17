package org.evensteven.feature

/**
 * Outcome of one user operation, before side effects are interpreted.
 *
 * This is the design's transition table as data: [decide] maps every
 * (state, operation) pair, and every unlisted pair defaults to
 * [Reject] with [FeatureRejectReason.INVALID_STATE].
 */
internal sealed interface FeatureDecision {
    data object BeginInstall : FeatureDecision
    data object BeginStart : FeatureDecision
    data object Join : FeatureDecision
    data object PreemptInstall : FeatureDecision
    data object PendingStop : FeatureDecision
    data object PendingDisable : FeatureDecision
    data class Stop(val to: FeatureInstallState) : FeatureDecision
    data class Move(val to: FeatureInstallState) : FeatureDecision
    data object Enable : FeatureDecision
    data object Uninstall : FeatureDecision
    data object NoOp : FeatureDecision
    data class Reject(val reason: FeatureRejectReason) : FeatureDecision
}

/**
 * The pure transition table.
 *
 * [installable] is the availability guard for install attempts. Anything not
 * listed is rejected with the state unchanged; disable wins over stop because
 * pending intent is checked with pendingDisable first.
 */
internal fun decide(
    state: FeatureInstallState,
    operation: FeatureOperation,
    installable: Boolean,
): FeatureDecision = when (state) {
    FeatureInstallState.ABSENT -> when (operation) {
        FeatureOperation.INSTALL ->
            if (installable) FeatureDecision.BeginInstall
            else FeatureDecision.Reject(FeatureRejectReason.NOT_INSTALLABLE)
        FeatureOperation.CANCEL -> FeatureDecision.NoOp
        FeatureOperation.DISABLE -> FeatureDecision.Move(FeatureInstallState.DISABLED)
        FeatureOperation.UNINSTALL -> FeatureDecision.NoOp
        else -> FeatureDecision.Reject(FeatureRejectReason.INVALID_STATE)
    }

    FeatureInstallState.INSTALLING -> when (operation) {
        FeatureOperation.INSTALL -> FeatureDecision.Join
        FeatureOperation.CANCEL -> FeatureDecision.PreemptInstall
        else -> FeatureDecision.Reject(FeatureRejectReason.INVALID_STATE)
    }

    FeatureInstallState.CANCELLED -> when (operation) {
        FeatureOperation.INSTALL ->
            if (installable) FeatureDecision.BeginInstall
            else FeatureDecision.Reject(FeatureRejectReason.NOT_INSTALLABLE)
        FeatureOperation.CANCEL -> FeatureDecision.NoOp
        FeatureOperation.DISABLE -> FeatureDecision.Move(FeatureInstallState.DISABLED)
        FeatureOperation.UNINSTALL -> FeatureDecision.Uninstall
        else -> FeatureDecision.Reject(FeatureRejectReason.INVALID_STATE)
    }

    FeatureInstallState.INSTALLED -> when (operation) {
        FeatureOperation.START -> FeatureDecision.BeginStart
        FeatureOperation.DISABLE -> FeatureDecision.Move(FeatureInstallState.DISABLED)
        FeatureOperation.UNINSTALL -> FeatureDecision.Uninstall
        FeatureOperation.INSTALL,
        FeatureOperation.CANCEL,
        FeatureOperation.STOP,
        FeatureOperation.ENABLE -> FeatureDecision.NoOp
    }

    FeatureInstallState.STARTING -> when (operation) {
        FeatureOperation.START -> FeatureDecision.Join
        FeatureOperation.STOP -> FeatureDecision.PendingStop
        FeatureOperation.DISABLE -> FeatureDecision.PendingDisable
        else -> FeatureDecision.Reject(FeatureRejectReason.INVALID_STATE)
    }

    FeatureInstallState.READY -> when (operation) {
        FeatureOperation.STOP -> FeatureDecision.Stop(FeatureInstallState.INSTALLED)
        FeatureOperation.DISABLE -> FeatureDecision.Stop(FeatureInstallState.DISABLED)
        FeatureOperation.INSTALL,
        FeatureOperation.START,
        FeatureOperation.ENABLE -> FeatureDecision.NoOp
        else -> FeatureDecision.Reject(FeatureRejectReason.INVALID_STATE)
    }

    FeatureInstallState.FAILED -> when (operation) {
        FeatureOperation.INSTALL ->
            if (installable) FeatureDecision.BeginInstall
            else FeatureDecision.Reject(FeatureRejectReason.NOT_INSTALLABLE)
        FeatureOperation.START -> FeatureDecision.BeginStart
        FeatureOperation.DISABLE -> FeatureDecision.Move(FeatureInstallState.DISABLED)
        FeatureOperation.UNINSTALL -> FeatureDecision.Uninstall
        else -> FeatureDecision.Reject(FeatureRejectReason.INVALID_STATE)
    }

    FeatureInstallState.DISABLED -> when (operation) {
        FeatureOperation.ENABLE -> FeatureDecision.Enable
        FeatureOperation.UNINSTALL -> FeatureDecision.Uninstall
        FeatureOperation.DISABLE -> FeatureDecision.NoOp
        else -> FeatureDecision.Reject(FeatureRejectReason.INVALID_STATE)
    }
}
