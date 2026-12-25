package org.evensteven.phone.network

import org.evensteven.tsbridge.Tsbridge

/**
 * Switch-on tailnet relay for the remote-control listener (#489 W5),
 * moved here from [EmbeddedTailscaleManager] so switch-off builds carry no
 * relay entry point. The native functions exist only in the lab bridge
 * (`tailscale-bridge-lab.aar`, Go build tag `remotecontrol`). They are
 * looked up by name so that a switch-on build without the lab library also
 * builds with the standard bridge;
 * then there is no tailnet leg and [ensureLabRelay] returns null.
 */

/**
 * Ensures the tsnet-only lab listener relaying tailnetPort ->
 * 127.0.0.1:[localPort]. Returns the bound tailnet port, or null when
 * the bridge is unavailable or the node is not RUNNING. The Kotlin
 * loopback transport behind it still enforces Ed25519 on every request.
 */
internal fun EmbeddedTailscaleManager.ensureLabRelay(
    localPort: Int,
    tailnetPort: Int,
    requiredTag: String,
): Int? {
    if (!bridgeDelivered) return null
    if (_status.value.state != EmbeddedTailscaleState.RUNNING) return null
    if (localPort !in 1..65535 || tailnetPort !in 1024..65535) return null
    val port = runCatching {
        Tsbridge::class.java.getMethod(
            "ensureRemoteControlRelay",
            Long::class.javaPrimitiveType, Long::class.javaPrimitiveType, String::class.java,
        ).invoke(null, localPort.toLong(), tailnetPort.toLong(), requiredTag).let { (it as Long).toInt() }
    }.getOrDefault(-1)
    return port.takeIf { it > 0 }
}

/** Stops the lab tailnet listener (idempotent). */
internal fun EmbeddedTailscaleManager.stopLabRelay() {
    if (!bridgeDelivered) return
    runCatching { Tsbridge::class.java.getMethod("stopRemoteControlRelay").invoke(null) }
}
