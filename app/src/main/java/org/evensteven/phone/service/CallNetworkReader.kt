package org.evensteven.phone.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.telephony.CellSignalStrengthLte
import android.telephony.CellSignalStrengthNr
import android.telephony.TelephonyManager
import java.util.concurrent.atomic.AtomicBoolean
import org.evensteven.phone.sip.CallNetworkSample
import org.evensteven.phone.sip.CellularType
import org.evensteven.phone.sip.NetworkTransport

/**
 * #819 telemetry 3: per-second network readings for the call-quality tracker.
 *
 * Lifecycle is the media watchdog's: [start] registers a default-network
 * callback, [stop] removes it, and nothing runs outside a call. No new
 * permission (all reads are the no-permission rows of the #819 table) and
 * never a location request: without it Android withholds network names,
 * access point addresses and cell identity, which this app must not store
 * anyway. Every value that cannot be read stays null in the sample.
 *
 * [assemble] is the pure mapping core (primitive in, sample out) so the
 * transport/VPN/blocked/unknown mapping is unit-testable without Android;
 * the Android reads below are thin feeds into it.
 */
internal class CallNetworkReader(context: Context) {

    /** Primitive snapshot of everything [assemble] needs for one second. */
    internal data class Raw(
        val wifi: Boolean,
        val cellular: Boolean,
        val otherTransport: Boolean,
        val vpn: Boolean,
        val validated: Boolean?,
        val blocked: Boolean,
        val defaultNetworkChanges: Int,
        val wifiDbm: Int?,
        val wifiFrequencyMhz: Int?,
        val wifiTxLinkMbps: Int?,
        val wifiRxLinkMbps: Int?,
        val cellularLevel: Int?,
        val cellularDbm: Int?,
        val cellularType: CellularType?,
        val frozen: Boolean,
    )

    internal companion object {
        /** Pure assembly: capabilities booleans + readings -> one sample. */
        fun assemble(raw: Raw): CallNetworkSample {
            val transport = when {
                raw.wifi -> NetworkTransport.WIFI
                raw.cellular -> NetworkTransport.CELLULAR
                raw.otherTransport -> NetworkTransport.OTHER
                else -> NetworkTransport.NONE
            }
            return CallNetworkSample(
                transport = transport,
                vpn = raw.vpn,
                validated = raw.validated,
                blocked = raw.blocked,
                defaultNetworkChanges = raw.defaultNetworkChanges,
                wifiDbm = raw.wifiDbm,
                wifiFrequencyMhz = raw.wifiFrequencyMhz,
                wifiTxLinkMbps = raw.wifiTxLinkMbps,
                wifiRxLinkMbps = raw.wifiRxLinkMbps,
                cellularLevel = raw.cellularLevel,
                cellularDbm = raw.cellularDbm,
                cellularType = raw.cellularType,
                frozen = raw.frozen,
            )
        }
    }

    private val appContext = context.applicationContext
    private val connectivity =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wifiManager =
        appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val telephony =
        appContext.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
    private val powerManager =
        appContext.getSystemService(Context.POWER_SERVICE) as PowerManager

    private val running = AtomicBoolean(false)
    private val handler = Handler(Looper.getMainLooper())

    // Callback-owned state; touched only on the main handler thread or in
    // sample() under the same lock-ish discipline (watchdog runs on main-
    // confined scope sequencing, callbacks posted to main handler).
    private var capsWifi = false
    private var capsCellular = false
    private var capsOther = false
    private var capsVpn = false
    private var capsValidated: Boolean? = null
    private var blockedNow = false
    private var changes = 0
    private var lastDefault: Network? = null
    private var hadDefault = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (hadDefault && lastDefault != null && lastDefault != network) {
                changes++
            }
            lastDefault = network
            hadDefault = true
            capsWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            capsCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            capsOther = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)
            capsVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            capsValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }

        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
            if (network == lastDefault) blockedNow = blocked
        }

        override fun onLost(network: Network) {
            if (network == lastDefault) {
                lastDefault = null
                blockedNow = false
            }
        }
    }

    /** Idempotent: a second start (call switch) keeps counting changes. */
    fun start() {
        if (!running.compareAndSet(false, true)) return
        changes = 0
        lastDefault = null
        hadDefault = false
        blockedNow = false
        runCatching { connectivity.registerDefaultNetworkCallback(callback, handler) }
            .onFailure { running.set(false) }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { connectivity.unregisterNetworkCallback(callback) }
    }

    /** One sample now; safe (all-unknown) when not started. */
    @Suppress("DEPRECATION")
    fun sample(): CallNetworkSample {
        val info = runCatching { wifiManager.connectionInfo }.getOrNull()
        // WifiInfo.getRssi() reports -127 when there is no usable reading.
        val rssi = info?.rssi?.takeIf { it > -127 }
        val freq = info?.frequency?.takeIf { it > 0 }
        val tx = info?.txLinkSpeedMbps?.takeIf { it > 0 }
        val rx = info?.rxLinkSpeedMbps?.takeIf { it > 0 }

        var cellLevel: Int? = null
        var cellDbm: Int? = null
        var cellType: CellularType? = null
        // Telephony reads need READ_PHONE_STATE (a phone app holds it once
        // granted); without it every cellular field simply stays unknown.
        val phoneState = androidx.core.content.ContextCompat.checkSelfPermission(
            appContext, Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (phoneState && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val ss = runCatching { telephony.signalStrength }.getOrNull()
            if (ss != null) {
                cellLevel = runCatching { ss.level.takeIf { it in 0..4 } }.getOrNull()
                val lte = runCatching {
                    ss.getCellSignalStrengths(CellSignalStrengthLte::class.java).firstOrNull()
                }.getOrNull()
                val nr = runCatching {
                    ss.getCellSignalStrengths(CellSignalStrengthNr::class.java).firstOrNull()
                }.getOrNull()
                when {
                    lte != null -> {
                        cellDbm = lte.rsrp.takeIf { it > Int.MIN_VALUE + 1 }
                        cellType = CellularType.LTE
                    }
                    nr != null -> {
                        cellDbm = nr.ssRsrp.takeIf { it > Int.MIN_VALUE + 1 }
                        cellType = CellularType.NR
                    }
                }
            }
        }
        if (phoneState && cellType == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            cellType = runCatching {
                when (telephony.dataNetworkType) {
                    TelephonyManager.NETWORK_TYPE_LTE -> CellularType.LTE
                    TelephonyManager.NETWORK_TYPE_NR -> CellularType.NR
                    TelephonyManager.NETWORK_TYPE_UNKNOWN -> null
                    else -> CellularType.OTHER
                }
            }.getOrNull()
        }

        return assemble(
            Raw(
                wifi = capsWifi,
                cellular = capsCellular,
                otherTransport = capsOther,
                vpn = capsVpn,
                validated = capsValidated,
                blocked = blockedNow,
                defaultNetworkChanges = changes,
                wifiDbm = rssi,
                wifiFrequencyMhz = freq,
                wifiTxLinkMbps = tx,
                wifiRxLinkMbps = rx,
                cellularLevel = cellLevel,
                cellularDbm = cellDbm,
                cellularType = cellType,
                frozen = !powerManager.isInteractive,
            )
        )
    }
}
