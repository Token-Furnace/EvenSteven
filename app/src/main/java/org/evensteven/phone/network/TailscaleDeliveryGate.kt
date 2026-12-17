package org.evensteven.phone.network

/**
 * Pure, fail-closed delivery gate for the embedded Tailscale bridge.
 *
 * The Go bridge is moving out of the Play base into an on-demand feature
 * module. Until that feature is delivered and verified at runtime,
 * [bridgePresent] stays false and no native or factory path may be entered.
 *
 * [alreadyRunning] uses the same meaning as [EmbeddedBridgeLifecycle.isActive]:
 * the bridge has been started and the embedded-Tailscale setting is still
 * enabled (`started && enabled`). A merely desired setting is not "running".
 *
 * Decision table (first matching row wins):
 *
 * | bridgePresent | enabled | alreadyRunning | decision      |
 * |---------------|---------|----------------|---------------|
 * | false         | any     | any            | UNAVAILABLE   |
 * | true          | false   | any            | SKIP_DISABLED |
 * | true          | true    | true           | SKIP_RUNNING  |
 * | true          | true    | false          | START         |
 *
 * Absent-bridge and disabled inputs can never yield [Decision.START].
 */
object TailscaleDeliveryGate {
    enum class Decision {
        START,
        SKIP_DISABLED,
        SKIP_RUNNING,
        UNAVAILABLE
    }

    fun decide(
        bridgePresent: Boolean,
        enabled: Boolean,
        alreadyRunning: Boolean
    ): Decision = when {
        !bridgePresent -> Decision.UNAVAILABLE
        !enabled -> Decision.SKIP_DISABLED
        alreadyRunning -> Decision.SKIP_RUNNING
        else -> Decision.START
    }
}
