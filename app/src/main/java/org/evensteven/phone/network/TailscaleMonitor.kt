package org.evensteven.phone.network

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.NetworkInterface

@Immutable
data class TailscaleStatus(
    val isInstalled: Boolean = false,
    val isConnected: Boolean = false,
    val tailscaleIp: String? = null
)

/**
 * Native, zero-SDK Tailscale integration for Android:
 * - Detects active Tailnet VPN (RFC 6598 100.64.0.0/10 CGNAT range) via NetworkInterface & ConnectivityManager.
 * - Watches VPN connect/disconnect events to trigger immediate SIP re-registration over Tailnet.
 * - Identifies Tailscale IPs (100.64.0.0–100.127.255.255) & MagicDNS (*.ts.net) so Linphone disables
 *   public STUN and routes SIP/RTP directly through the WireGuard mesh.
 */
class TailscaleMonitor(
    context: Context,
    private val onTailnetChanged: (connected: Boolean) -> Unit
) {
    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val _status = MutableStateFlow(TailscaleStatus())
    val status: StateFlow<TailscaleStatus> = _status.asStateFlow()

    private var registered = false

    private val vpnCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            refresh(notifyIfChanged = true)
        }

        override fun onLost(network: Network) {
            refresh(notifyIfChanged = true)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            refresh(notifyIfChanged = true)
        }
    }

    init {
        refresh(notifyIfChanged = false)
        registerNetworkCallback()
    }

    private fun registerNetworkCallback() {
        if (registered) return
        runCatching {
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            connectivityManager.registerNetworkCallback(request, vpnCallback)
            registered = true
        }
    }

    fun refresh(notifyIfChanged: Boolean = false) {
        val prevConnected = _status.value.isConnected
        val installed = isTailscaleAppInstalled(appContext)
        val tailIp = detectActiveTailscaleIpv4()
        val hasVpnTransport = hasActiveVpnTransport()
        val connected = tailIp != null && (hasVpnTransport || installed)

        _status.value = TailscaleStatus(
            isInstalled = installed,
            isConnected = connected,
            tailscaleIp = tailIp
        )

        if (notifyIfChanged && connected != prevConnected) {
            onTailnetChanged(connected)
        }
    }

    private fun hasActiveVpnTransport(): Boolean {
        return runCatching {
            connectivityManager.allNetworks.any { net ->
                connectivityManager.getNetworkCapabilities(net)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        }.getOrDefault(false)
    }

    private fun detectActiveTailscaleIpv4(): String? {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (isTailscaleIpv4(ip)) {
                            return ip
                        }
                    }
                }
            }
            null
        }.getOrNull()
    }

    companion object {
        const val TAILSCALE_PACKAGE = "com.tailscale.ipn"

        fun isTailscaleAppInstalled(context: Context): Boolean {
            return runCatching {
                context.packageManager.getPackageInfo(TAILSCALE_PACKAGE, 0)
                true
            }.getOrDefault(false)
        }

        fun launchTailscaleApp(context: Context): Boolean {
            val intent = context.packageManager.getLaunchIntentForPackage(TAILSCALE_PACKAGE) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)
        }

        /**
         * Pure JVM check: returns true if [host] is a Tailscale CGNAT IPv4 (100.64.0.0/10)
         * or a Tailscale MagicDNS hostname (*.ts.net).
         */
        fun isTailscaleAddress(host: String): Boolean {
            val clean = host.trim()
                .lowercase()
                .removePrefix("sip:")
                .removePrefix("sips:")
                .substringAfter('@')
                .substringBefore(':')
                .substringBefore(';')
                .trimEnd('.')
            if (clean.isEmpty()) return false
            if (clean.endsWith(".ts.net") && clean.length > ".ts.net".length) return true
            return isTailscaleIpv4(clean)
        }

        /**
         * RFC 6598 / Tailscale CGNAT IPv4 range: 100.64.0.0 – 100.127.255.255.
         */
        fun isTailscaleIpv4(ip: String): Boolean {
            val parts = ip.trim().split('.')
            if (parts.size != 4) return false
            val o0 = parts[0].toIntOrNull() ?: return false
            val o1 = parts[1].toIntOrNull() ?: return false
            val o2 = parts[2].toIntOrNull() ?: return false
            val o3 = parts[3].toIntOrNull() ?: return false
            if (o0 != 100) return false
            if (o1 !in 64..127) return false
            if (o2 !in 0..255 || o3 !in 0..255) return false
            return true
        }
    }
}
