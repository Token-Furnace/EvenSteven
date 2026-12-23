package org.evensteven.phone.flightrecorder

import android.os.Handler
import java.io.File

/**
 * Slice-1 platform surface for [FlightRecorderHooks] (issue #744 spec B.6/B.8).
 *
 * Every Android call the hooks need lives behind this port so plain-JVM unit
 * tests drive the hooks with fakes: no android.jar stub is ever touched on the
 * host. [RealFlightPlatform] adapts the real system services; the hooks
 * themselves only see these plain data types.
 */

data class FlightServiceSummary(
    val voiceRegistered: Boolean? = null,
    val dataRegistered: Boolean? = null,
    val rat: Int? = null,
    val smsAvailable: Boolean? = null,
    val roaming: Boolean? = null,
    val rejectCause: Int? = null,
    val operatorNumeric: String? = null,
)

data class FlightRegInfo(
    val domain: Int,
    val transport: Int,
    val registered: Boolean,
    val rat: Int,
    val services: List<Int>,
    val rejectCause: Int,
    val cellIdentity: FlightCellIdentity? = null,
)

/** Cell identity as ServiceState reports it; null when fine location is not granted (spec B.6). */
data class FlightCellIdentity(
    val type: String? = null,
    val mcc: String? = null,
    val mnc: String? = null,
    val pci: Int? = null,
    val tac: Int? = null,
    val id: String? = null,
)

data class FlightDisplayInfo(
    val networkType: Int,
    val overrideNetworkType: Int,
    val roaming: Boolean,
)

data class FlightSubInfo(val subscriptionId: Int, val carrierName: String?)

data class FlightExitInfo(
    val reason: Int,
    val description: String?,
    val importance: Int,
    val pss: Long,
    val rss: Long,
    val timestamp: Long,
    val pid: Int,
    val processName: String?,
    val traceBytes: ByteArray?,
) {
    override fun equals(other: Any?): Boolean = other is FlightExitInfo &&
        reason == other.reason && description == other.description &&
        importance == other.importance && pss == other.pss && rss == other.rss &&
        timestamp == other.timestamp && pid == other.pid && processName == other.processName &&
        traceBytes.contentEquals(other.traceBytes ?: ByteArray(0))
    override fun hashCode(): Int {
        var h = reason
        h = h * 31 + (description?.hashCode() ?: 0)
        h = h * 31 + importance
        h = h * 31 + (pss xor (pss ushr 32)).toInt()
        h = h * 31 + (rss xor (rss ushr 32)).toInt()
        h = h * 31 + (timestamp xor (timestamp ushr 32)).toInt()
        h = h * 31 + pid
        return h
    }
}

data class FlightStartInfo(
    val reason: Int,
    val startType: Int,
    val startupState: Int,
    val timestamps: Map<Int, Long>,
)

/** [rows] is null when the table was not read; [error] then says why. */
data class FlightRawSnapshot(
    val rows: Int?,
    val oldestAgeMs: Long?,
    val error: String? = null,
) {
    companion object {
        val UNAVAILABLE = FlightRawSnapshot(null, null, FlightSmsStateReader.UNAVAILABLE)
    }
}

data class FlightLinkSnapshot(
    val interfaceName: String?,
    val linkAddresses: List<String>,
    val dnsServers: List<String>,
)

/** Callbacks the hooks hand to the platform; the platform adapts android types. */
interface HooksTelephonyCallback {
    fun onServiceStateChanged(summary: FlightServiceSummary, regInfos: List<FlightRegInfo>)
    fun onDisplayInfoChanged(info: FlightDisplayInfo)
}

interface HooksSubscriptionsListener {
    fun onSubscriptionsChanged()
}

interface HooksNetworkCallback {
    fun onAvailable(netHandle: Long, link: FlightLinkSnapshot?)
    fun onLost(netHandle: Long)
    fun onBlockedStatusChanged(blocked: Boolean)
}

interface HooksBroadcastReceiver {
    fun onReceive(action: String, extras: Map<String, Any?>)
}

/** One cancellable delayed post on the recorder loop. */
interface FlightCancellable {
    fun cancel()
}

/**
 * The recorder thread: one looper/executor the platform owns so the hooks
 * stay android-free on the host. Callbacks land here, never on main.
 */
interface FlightRecorderLoop {
    val threadName: String
    fun post(r: Runnable)
    fun execute(r: Runnable)
    fun postDelayed(r: Runnable, delayMs: Long): FlightCancellable
    fun quit()
}

interface FlightPlatform {

    val filesDir: File
    val packageName: String

    fun nowWallMs(): Long
    fun nowMonoMs(): Long
    fun bootId(): Long
    fun pid(): Int

    /** The recorder loop as an android Handler, for registrations that take one (never main). */
    fun handlerFor(loop: FlightRecorderLoop): android.os.Handler? = null

    /** Creates the recorder loop; the hooks schedule the heartbeat on it. */
    fun createRecorderLoop(name: String): FlightRecorderLoop

    // registrations: every register takes the hooks-side listener plus the loop
    // the platform must deliver callbacks on (never main).
    fun registerTelephonyCallback(listener: HooksTelephonyCallback, loop: FlightRecorderLoop)
    fun unregisterTelephonyCallback(listener: HooksTelephonyCallback)

    fun registerImsNetworkCallback(listener: HooksNetworkCallback, loop: FlightRecorderLoop)
    fun unregisterImsNetworkCallback(listener: HooksNetworkCallback)

    fun registerDefaultNetworkCallback(listener: HooksNetworkCallback, loop: FlightRecorderLoop)
    fun unregisterDefaultNetworkCallback(listener: HooksNetworkCallback)

    fun registerSubscriptionsListener(listener: HooksSubscriptionsListener, loop: FlightRecorderLoop)
    fun unregisterSubscriptionsListener(listener: HooksSubscriptionsListener)

    fun registerDefaultSmsPackageReceiver(receiver: HooksBroadcastReceiver, loop: FlightRecorderLoop)
    fun unregisterDefaultSmsPackageReceiver(receiver: HooksBroadcastReceiver)

    // polls
    /** Null when this build cannot read the SMS role (never reported as "not held"). */
    fun roleHeldSms(): Boolean?
    /** Null when this build cannot read it; [FlightSmsPackage.name] null when no default app is set. */
    fun defaultSmsPackage(): FlightSmsPackage?
    fun defaultSmsSubId(): Int
    fun activeDataSubId(): Int
    fun activeSubs(): List<FlightSubInfo>
    fun serviceStateSnapshot(): FlightServiceSummary
    fun regInfoSnapshot(): List<FlightRegInfo>
    fun imsNetworkUp(): Boolean
    fun dozeDeep(): Boolean
    fun dozeLight(): Boolean
    fun batterySaver(): Boolean
    fun standbyBucket(): Int
    fun backgroundRestricted(): Boolean
    fun ignoringBatteryOptimizations(): Boolean
    fun processImportance(): Int
    fun airplaneMode(): Boolean
    fun queryRawTable(): FlightRawSnapshot
    /** Fine location granted: without it records say `cell: null` (spec B.6). */
    fun fineLocationGranted(): Boolean = false

    // process history
    fun exitInfos(): List<FlightExitInfo>
    fun startInfos(): List<FlightStartInfo>
}
