package org.evensteven.phone.flightrecorder

import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * JVM fake of [FlightPlatform] for the slice-1 hooks tests: counts every
 * registration into [registry] so leak tests can assert symmetric
 * start/stop, and serves a controllable clock.
 */
class FakeFlightPlatform(
    root: File,
    var wallMs: Long = 1_700_000_000_000L,
    var monoMs: Long = 5_000_000L,
) : FlightPlatform {

    val rootDir: File = root
    override val filesDir: File = File(root, "flightrecorder")

    val registry = mutableSetOf<String>()
    val loopThreadName = "flightrecorder-hooks"
    val loops = mutableListOf<FlightRecorderLoop>()

    /** False: behaves like a release build, which has no SMS state reader. */
    var smsStateReadable = true
    var roleHeld = false
    var defaultPkg: String? = null
    var imsUpPoll = false
    var raw: FlightRawSnapshot = FlightRawSnapshot(0, null)
    var exits: List<FlightExitInfo> = emptyList()
    var starts: List<FlightStartInfo> = emptyList()
    var subs: List<FlightSubInfo> = emptyList()
    var airplane = false

    override val packageName: String = "org.evensteven.phone"

    override fun nowWallMs(): Long = wallMs
    override fun nowMonoMs(): Long = monoMs
    override fun bootId(): Long = 7L
    override fun pid(): Int = 4242

    override fun createRecorderLoop(name: String): FlightRecorderLoop {
        registry.add("loop:$name")
        val executor: ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { r -> Thread(r, loopThreadName).also { it.isDaemon = true } }
        val created = object : FlightRecorderLoop {
            override val threadName: String = name
            override fun post(r: Runnable) { executor.execute(r) }
            override fun execute(r: Runnable) { executor.execute(r) }
            override fun postDelayed(r: Runnable, delayMs: Long): FlightCancellable {
                val f = executor.schedule({ executor.execute(r) }, delayMs, TimeUnit.MILLISECONDS)
                val cancellable = object : FlightCancellable {
                    override fun cancel() { f.cancel(false) }
                }
                return cancellable
            }
            override fun quit() {
                registry.remove("loop:$name")
                executor.shutdown()
                try { executor.awaitTermination(2, TimeUnit.SECONDS) } catch (e: InterruptedException) { }
            }
        }
        loops.add(created)
        return created
    }

    var telephonyListenerRef: HooksTelephonyCallback? = null
    var imsListenerRef: HooksNetworkCallback? = null
    var defaultListenerRef: HooksNetworkCallback? = null
    var subsListenerRef: HooksSubscriptionsListener? = null
    var smsPackageReceiverRef: HooksBroadcastReceiver? = null

    override fun registerTelephonyCallback(listener: HooksTelephonyCallback, loop: FlightRecorderLoop) {
        registry.add("telephony")
        telephonyListenerRef = listener
    }
    override fun unregisterTelephonyCallback(listener: HooksTelephonyCallback) { registry.remove("telephony"); telephonyListenerRef = null }
    override fun registerImsNetworkCallback(listener: HooksNetworkCallback, loop: FlightRecorderLoop) {
        registry.add("imsNet")
        imsListenerRef = listener
    }
    override fun unregisterImsNetworkCallback(listener: HooksNetworkCallback) { registry.remove("imsNet"); imsListenerRef = null }
    override fun registerDefaultNetworkCallback(listener: HooksNetworkCallback, loop: FlightRecorderLoop) {
        registry.add("defaultNet")
        defaultListenerRef = listener
    }
    override fun unregisterDefaultNetworkCallback(listener: HooksNetworkCallback) { registry.remove("defaultNet"); defaultListenerRef = null }
    override fun registerSubscriptionsListener(listener: HooksSubscriptionsListener, loop: FlightRecorderLoop) {
        registry.add("subscriptions")
        subsListenerRef = listener
    }
    override fun unregisterSubscriptionsListener(listener: HooksSubscriptionsListener) { registry.remove("subscriptions"); subsListenerRef = null }
    override fun registerDefaultSmsPackageReceiver(receiver: HooksBroadcastReceiver, loop: FlightRecorderLoop) {
        registry.add("smsPackageReceiver")
        smsPackageReceiverRef = receiver
    }
    override fun unregisterDefaultSmsPackageReceiver(receiver: HooksBroadcastReceiver) { registry.remove("smsPackageReceiver"); smsPackageReceiverRef = null }

    override fun roleHeldSms(): Boolean? = if (smsStateReadable) roleHeld else null
    override fun defaultSmsPackage(): FlightSmsPackage? = if (smsStateReadable) FlightSmsPackage(defaultPkg) else null
    override fun defaultSmsSubId(): Int = 1
    override fun activeDataSubId(): Int = 1
    override fun activeSubs(): List<FlightSubInfo> = subs
    override fun serviceStateSnapshot(): FlightServiceSummary = FlightServiceSummary()
    override fun regInfoSnapshot(): List<FlightRegInfo> = emptyList()
    override fun imsNetworkUp(): Boolean = imsUpPoll
    override fun dozeDeep(): Boolean = false
    override fun dozeLight(): Boolean = false
    override fun batterySaver(): Boolean = false
    override fun standbyBucket(): Int = 10
    override fun backgroundRestricted(): Boolean = false
    override fun ignoringBatteryOptimizations(): Boolean = true
    override fun processImportance(): Int = 100
    override fun airplaneMode(): Boolean = airplane
    override fun queryRawTable(): FlightRawSnapshot = raw

    override fun exitInfos(): List<FlightExitInfo> = exits
    override fun startInfos(): List<FlightStartInfo> = starts

    fun resetRegistry() { registry.clear() }

    fun threadsNamed(prefix: String): List<String> =
        Thread.getAllStackTraces().keys.map { it.name }.filter { it.contains(prefix) }
}
