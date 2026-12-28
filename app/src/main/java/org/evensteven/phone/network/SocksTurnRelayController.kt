package org.evensteven.phone.network

import java.util.concurrent.atomic.AtomicBoolean
import org.evensteven.feature.TailnetBridge
import org.evensteven.phone.sip.SocksTurnRelayPolicy

/**
 * Pure JVM controller for SOCKS5 and SOCKS5+TURN network-plugin relays behind
 * [EmbeddedTailscaleManager] (issues #52/#53).
 *
 * Independent of embedded Tailscale (`tsnet`) state:
 * - validates inputs fail-closed before touching the native bridge;
 * - installs the bridge [TailnetBridge.RelayEventListener] once and dispatches
 *   rebound / media-failed callbacks through [mainPoster];
 * - requests the Android default-network monitor whenever SOCKS5+TURN relays
 *   are active, and triggers `rebindSocksTurnRelays()` on Wi-Fi <-> LTE / IP
 *   transitions even when embedded Tailscale is OFF;
 * - never caches ports in the app layer (so password/TURN token rotation
 *   reaches the Go bridge on every call) and never logs any secret values.
 */
internal class SocksTurnRelayController(
    private val bridgeDelivered: Boolean,
    private val bridgeProvider: () -> TailnetBridge,
    private val caCertPathProvider: () -> String,
    private val ensureNetworkMonitor: () -> Unit,
    private val mainPoster: (Runnable) -> Unit,
    private val onSocksTurnRebound: (String) -> Unit = {},
    private val onSocksTurnMediaFailed: (String, String) -> Unit = { _, _ -> },
    private val rebindExecutor: (() -> Unit) -> Unit = { it() },
) {
    private val relayListenerInstalled = AtomicBoolean(false)
    private val networkLock = Any()
    private var lastNetworkToken: Any? = null
    private var lastLinkAddresses: Set<String>? = null
    private var networkLostSinceAvailable = false

    @Volatile
    private var activeSocksTurnRelays = false

    val hasActiveRelays: Boolean
        get() = activeSocksTurnRelays

    fun shouldKeepNetworkMonitor(embeddedTailscaleEnabled: Boolean): Boolean =
        embeddedTailscaleEnabled || activeSocksTurnRelays

    fun ensureSocksSipRelay(
        proxyHost: String,
        proxyPort: Int,
        proxyUser: String,
        proxyPass: String,
        proxyTls: Boolean = false,
        remoteHost: String,
        remotePort: Int,
    ): Int? {
        if (!bridgeDelivered) return null
        val proxy = proxyHost.trim()
        val host = remoteHost.trim()
        if (proxy.isEmpty() || host.isEmpty()) return null
        if (proxyPort !in 1..65535 || remotePort !in 1..65535) return null
        val caCertPath = caCertPathProvider()
        val port = runCatching {
            bridgeProvider().ensureSocksSipRelay(
                proxy, proxyPort.toLong(), proxyUser, proxyPass, proxyTls,
                host, remotePort.toLong(), caCertPath,
            ).toInt()
        }.getOrDefault(-1)
        // Issue #625: relay-setup TLS date failures pass through as
        // their negative codes so admission can render the dedicated
        // clock-skew reason; issue #1116: the certificate-not-trusted
        // code (-4) passes through the same way. Any other
        // non-positive stays null.
        return if (port > 0 ||
            port == SocksTurnRelayPolicy.SETUP_TLS_CERT_EXPIRED ||
            port == SocksTurnRelayPolicy.SETUP_TLS_CERT_NOT_YET_VALID ||
            port == SocksTurnRelayPolicy.SETUP_TLS_CERT_UNTRUSTED
        ) {
            port
        } else {
            null
        }
    }

    fun ensureSocksTurnSipRelay(
        proxyHost: String,
        proxyPort: Int,
        proxyUser: String,
        proxyPass: String,
        proxyTls: Boolean,
        remoteHost: String,
        remotePort: Int,
        turnHost: String,
        turnPort: Int,
        turnUser: String,
        turnPass: String,
        turnRealm: String,
        turnTransport: String = "TLS",
    ): Int? {
        if (!bridgeDelivered) return null
        val proxy = proxyHost.trim()
        val host = remoteHost.trim()
        val turn = turnHost.trim()
        if (proxy.isEmpty() || host.isEmpty() || turn.isEmpty()) return null
        if (proxyPort !in 1..65535 || remotePort !in 1..65535 || turnPort !in 1..65535) return null
        val normalizedTransport = turnTransport.trim().uppercase().ifEmpty { "TLS" }
        if (normalizedTransport != "TLS" && normalizedTransport != "TCP" && normalizedTransport != "UDP") {
            return null
        }

        val bridge = runCatching { bridgeProvider() }.getOrNull() ?: return null
        installRelayEventListenerOnce(bridge)

        val caCertPath = caCertPathProvider()
        val port = runCatching {
            bridge.ensureSocksTurnSipRelay(
                proxy, proxyPort.toLong(), proxyUser, proxyPass, proxyTls,
                host, remotePort.toLong(),
                turn, turnPort.toLong(), turnUser, turnPass, turnRealm.trim(),
                normalizedTransport, caCertPath,
            ).toInt()
        }.getOrDefault(-1)
        if (port > 0) {
            activeSocksTurnRelays = true
            ensureNetworkMonitor()
            return port
        }
        // Issue #625: pass TLS date codes through (see above); issue
        // #1116: the certificate-not-trusted code (-4) passes through
        // the same way.
        return if (port == SocksTurnRelayPolicy.SETUP_TLS_CERT_EXPIRED ||
            port == SocksTurnRelayPolicy.SETUP_TLS_CERT_NOT_YET_VALID ||
            port == SocksTurnRelayPolicy.SETUP_TLS_CERT_UNTRUSTED
        ) {
            port
        } else {
            null
        }
    }

    private fun installRelayEventListenerOnce(bridge: TailnetBridge) {
        if (!relayListenerInstalled.compareAndSet(false, true)) return
        runCatching {
            bridge.setRelayEventListener(object : TailnetBridge.RelayEventListener {
                override fun onRelayRebound(key: String?) {
                    val safeKey = key.orEmpty()
                    mainPoster(Runnable { onSocksTurnRebound(safeKey) })
                }

                override fun onRelayMediaFailed(key: String?, reason: String?) {
                    val safeKey = key.orEmpty()
                    val safeReason = reason.orEmpty()
                    mainPoster(Runnable { onSocksTurnMediaFailed(safeKey, safeReason) })
                }
            })
        }.onFailure {
            relayListenerInstalled.set(false)
        }
    }

    fun onNetworkAvailable(networkToken: Any) {
        val shouldRebind = synchronized(networkLock) {
            val prev = lastNetworkToken
            val wasLost = networkLostSinceAvailable
            lastNetworkToken = networkToken
            networkLostSinceAvailable = false
            val switched = prev != null && prev != networkToken
            if (switched) {
                lastLinkAddresses = null
            }
            switched || wasLost
        }
        if (shouldRebind && activeSocksTurnRelays) {
            rebindSocksTurnRelays()
        }
    }

    fun onNetworkLost(networkToken: Any) {
        synchronized(networkLock) {
            if (lastNetworkToken == null || lastNetworkToken == networkToken) {
                networkLostSinceAvailable = true
            }
        }
    }

    fun onLinkPropertiesChanged(networkToken: Any, addresses: Set<String>) {
        val shouldRebind = synchronized(networkLock) {
            if (lastNetworkToken != null && lastNetworkToken != networkToken) {
                false
            } else {
                val prev = lastLinkAddresses
                lastLinkAddresses = addresses
                prev != null && addresses.isNotEmpty() && prev != addresses
            }
        }
        if (shouldRebind && activeSocksTurnRelays) {
            rebindSocksTurnRelays()
        }
    }

    fun rebindSocksTurnRelays() {
        if (!bridgeDelivered || !activeSocksTurnRelays) return
        rebindExecutor {
            runCatching { bridgeProvider().rebindSocksTurnRelays() }
        }
    }

    fun turnRelayStats(): String {
        if (!bridgeDelivered) return "{}"
        return runCatching { bridgeProvider().turnRelayStats().orEmpty().ifBlank { "{}" } }
            .getOrDefault("{}")
    }
}
