package org.evensteven.phone.network

import org.evensteven.feature.TailnetBridge
import org.evensteven.tsbridge.StatusCallback
import org.evensteven.tsbridge.Tsbridge

/** Adapter for the current bundled AAR. Only this file references gomobile types. */
internal class BundledTailnetBridge : TailnetBridge {
    override fun start(
        stateDirectory: String,
        hostname: String,
        authKey: String,
        controlUrl: String,
        listener: TailnetBridge.Listener
    ) {
        Tsbridge.start(stateDirectory, hostname, authKey, controlUrl, object : StatusCallback {
            override fun onStateChanged(state: String?, ip: String?, loginURL: String?, detail: String?) {
                listener.onStateChanged(state, ip, loginURL, detail)
            }

            override fun onLog(line: String?) = listener.onLog(line)
        })
    }

    override fun updateInterfaces(json: String) { Tsbridge.updateInterfaces(json) }
    override fun ensureSipRelay(host: String, port: Long, transport: String, caCertPath: String): Long =
        Tsbridge.ensureSipRelay(host, port, transport, caCertPath)
    override fun ensureRemoteControlRelay(localPort: Long, tailnetPort: Long, requiredTag: String): Long =
        Tsbridge.ensureRemoteControlRelay(localPort, tailnetPort, requiredTag)
    override fun stopRemoteControlRelay() { Tsbridge.stopRemoteControlRelay() }
    override fun ensureSocksSipRelay(
        proxyHost: String, proxyPort: Long, proxyUser: String, proxyPass: String,
        host: String, port: Long, caCertPath: String
    ): Long = Tsbridge.ensureSocksRelay(proxyHost, proxyPort, proxyUser, proxyPass, host, port, caCertPath)
    override fun rebindRelays() { Tsbridge.rebindRelays() }
    override fun stop() { Tsbridge.stop() }
    override fun logout() { Tsbridge.logout() }
}
