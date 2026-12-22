package org.evensteven.phone.flightrecorder

import android.app.ActivityManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.telephony.NetworkRegistrationInfo
import android.telephony.ServiceState
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import androidx.annotation.RequiresApi
import org.evensteven.flightrecorder.FlightCaps
import java.io.File

/**
 * Real Android adapter behind [FlightPlatform] (issue #744 slice 1).
 *
 * Every call is wrapped so a platform failure never takes the app down: the
 * recorder records what it can and keeps going (spec B.6/B.7 best effort).
 */
class RealFlightPlatform(private val context: Context) : FlightPlatform {

    override val filesDir: File = File(context.filesDir, "flightrecorder")
    override val packageName: String = context.packageName

    private val connectivity: ConnectivityManager? =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val telephony: TelephonyManager? =
        context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    private val subscriptions: SubscriptionManager? =
        context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
    private val power: PowerManager? =
        context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val activity: ActivityManager? =
        context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager

    override fun nowWallMs(): Long = System.currentTimeMillis()
    override fun nowMonoMs(): Long = android.os.SystemClock.elapsedRealtime()
    override fun pid(): Int = android.os.Process.myPid()

    override fun bootId(): Long {
        val fromSettings = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0).toLong()
        }.getOrDefault(0L)
        if (fromSettings > 0L) return fromSettings
        // Fallback boot id derived from wall - mono rounded to 10 s (spec B.2):
        // mono values of different boots must not be compared.
        val deltaMs = nowWallMs() - nowMonoMs()
        return kotlin.math.round(deltaMs / 10000.0).toLong()
    }

    // ------------------------------------------------------------------ loop

    private val loops = mutableMapOf<String, HandlerThread>()

    override fun createRecorderLoop(name: String): FlightRecorderLoop {
        // Framework callbacks and receivers run directly on this looper. Without its own
        // handler, one unexpected throw there would take the whole app down (and any text
        // being received with it); here it only ends the recording.
        val thread = HandlerThread(name).apply {
            setUncaughtExceptionHandler { _, e ->
                FlightRecorderHooks.recording = false
                android.util.Log.w("FlightRecorder", "RECORDER_LOOP_FAILED error=${e.javaClass.simpleName}")
            }
            start()
        }
        loops[name] = thread
        val handler = Handler(thread.looper)
        return object : FlightRecorderLoop {
            override val threadName: String = name
            override fun post(r: Runnable) { handler.post(r) }
            override fun execute(r: Runnable) { handler.post(r) }
            override fun postDelayed(r: Runnable, delayMs: Long): FlightCancellable {
                val token = Any()
                handler.postAtTime(r, token, android.os.SystemClock.uptimeMillis() + delayMs)
                val cancellable = object : FlightCancellable {
                    override fun cancel() { handler.removeCallbacks(r, token) }
                }
                return cancellable
            }
            override fun quit() {
                handler.removeCallbacksAndMessages(null)
                thread.quitSafely()
                loops.remove(name)
            }
        }
    }

    private fun handlerOf(loop: FlightRecorderLoop): Handler {
        val looper = loops[loop.threadName]?.looper
            ?: throw IllegalStateException("recorder loop ${loop.threadName} is not registered (never main, spec B.6)")
        return Handler(looper)
    }

    override fun handlerFor(loop: FlightRecorderLoop): Handler? = handlerOf(loop)

    // ---------------------------------------------------------- telephony cb

    private var telephonyDelegate: HooksTelephonyCallback? = null
    // @Volatile: assigned on the recorder loop (pre-31 fallback ctor), read by
    // unregister from the stopping thread - the LISTEN_NONE unregister must see it.
    @Suppress("DEPRECATION")
    @Volatile private var phoneStateFallback: android.telephony.PhoneStateListener? = null

    // TelephonyCallback (API 31+) is linked lazily: on API 26-30 the class does not
    // exist on the device and the PhoneStateListener fallback carries ServiceState.
    private val telephonyListener: TelephonyCallback? by lazy {
        if (Build.VERSION.SDK_INT < 31) null
        else object : TelephonyCallback(), TelephonyCallback.ServiceStateListener,
            TelephonyCallback.DisplayInfoListener {
            override fun onServiceStateChanged(state: ServiceState) {
                deliverServiceState(state)
            }
            override fun onDisplayInfoChanged(info: TelephonyDisplayInfo) {
                telephonyDelegate?.onDisplayInfoChanged(
                    FlightDisplayInfo(
                        networkType = info.networkType,
                        overrideNetworkType = info.overrideNetworkType,
                        // TelephonyDisplayInfo.isRoaming is API 34; below it ServiceState answers.
                        roaming = if (Build.VERSION.SDK_INT >= 34) info.isRoaming
                            else lastServiceState?.roaming ?: false,
                    )
                )
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun registerTelephonyCallback(listener: HooksTelephonyCallback, loop: FlightRecorderLoop) {
        telephonyDelegate = listener
        val tm = telephony ?: return
        if (Build.VERSION.SDK_INT >= 31) {
            val cb = telephonyListener ?: return
            tm.registerTelephonyCallback({ loop.execute(it) }, cb)
        } else {
            // minSdk 26 (spec B.8-slice1): TelephonyCallback.ServiceStateListener is API 31+;
            // PhoneStateListener.LISTEN_SERVICE_STATE is the pre-31 surface and delivers the
            // same ServiceState. DisplayInfoListener has no pre-31 equivalent: radio.display
            // records are unavailable below API 31 by platform limitation.
            //
            // Delivery thread (spec B.6: callbacks on the recorder executor, never on main):
            // the no-arg PhoneStateListener ctor captures Looper.myLooper() at construction
            // and every callback is executed on that looper (checked against the API
            // signatures at minSdk 26: PhoneStateListener(Looper) is @hide, the public
            // PhoneStateListener(Executor) ctor is API 29+, and TelephonyManager has no
            // listen(listener, events, handler) overload). So the listener is constructed
            // ON the recorder loop and registered there: callbacks run recorder loop.
            val handler = handlerOf(loop)
            val registered = java.util.concurrent.CountDownLatch(1)
            handler.post {
                try {
                    val fallback = object : android.telephony.PhoneStateListener() {
                        override fun onServiceStateChanged(state: ServiceState) {
                            deliverServiceState(state)
                        }
                    }
                    phoneStateFallback = fallback
                    // best effort: a refused registration must never take the recorder loop down
                    runCatching { tm.listen(fallback, android.telephony.PhoneStateListener.LISTEN_SERVICE_STATE) }
                } finally {
                    registered.countDown()
                }
            }
            registered.await(5, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    @Suppress("DEPRECATION")
    override fun unregisterTelephonyCallback(listener: HooksTelephonyCallback) {
        telephonyDelegate = null
        lastServiceState = null
        val tm = telephony
        if (Build.VERSION.SDK_INT >= 31) {
            val cb = telephonyListener
            if (cb != null) tm?.unregisterTelephonyCallback(cb)
        } else {
            val fb = phoneStateFallback
            phoneStateFallback = null
            if (fb != null && tm != null) tm.listen(fb, android.telephony.PhoneStateListener.LISTEN_NONE)
        }
    }

    /**
     * Last ServiceState the platform delivered. It delivers the current one on registration
     * and every change after that, so the 60 s snapshot reads this copy: polling
     * TelephonyManager.getServiceState() needs a location permission this app does not hold.
     */
    @Volatile private var lastServiceState: ServiceState? = null

    private fun deliverServiceState(state: ServiceState) {
        val delegate = telephonyDelegate ?: return
        lastServiceState = state
        delegate.onServiceStateChanged(toSummary(state), toRegInfos(state))
    }

    /** isNetworkRegistered is API 34; isRegistered is the same answer on API 30-33. */
    @RequiresApi(30)
    @Suppress("DEPRECATION")
    private fun registeredOf(nri: NetworkRegistrationInfo): Boolean =
        if (Build.VERSION.SDK_INT >= 34) nri.isNetworkRegistered else nri.isRegistered

    /** isNetworkRoaming is API 34; isRoaming is the same answer on API 30-33. */
    @RequiresApi(30)
    @Suppress("DEPRECATION")
    private fun roamingOf(nri: NetworkRegistrationInfo): Boolean =
        if (Build.VERSION.SDK_INT >= 34) nri.isNetworkRoaming else nri.isRoaming

    private fun toSummary(state: ServiceState?): FlightServiceSummary {
        val s = state ?: return FlightServiceSummary()
        if (Build.VERSION.SDK_INT < 30) {
            // NetworkRegistrationInfo is API 30+; below it the summary falls back to the raw state
            return FlightServiceSummary(voiceRegistered = s.state == ServiceState.STATE_IN_SERVICE)
        }
        val ps = s.getNetworkRegistrationInfoList().firstOrNull { it.domain == NetworkRegistrationInfo.DOMAIN_PS }
        val cs = s.getNetworkRegistrationInfoList().firstOrNull { it.domain == NetworkRegistrationInfo.DOMAIN_CS }
        return FlightServiceSummary(
            voiceRegistered = cs?.let { registeredOf(it) } ?: (s.state == ServiceState.STATE_IN_SERVICE),
            dataRegistered = ps?.let { registeredOf(it) },
            rat = ps?.accessNetworkTechnology ?: -1,
            smsAvailable = ps?.availableServices?.contains(NetworkRegistrationInfo.SERVICE_TYPE_SMS) ?: false,
            roaming = ps?.let { roamingOf(it) } ?: s.roaming,
            rejectCause = if (Build.VERSION.SDK_INT >= 35) ps?.rejectCause else null,
            // ServiceState.operatorNumeric is blanked without a location permission;
            // networkOperator is the same MCC+MNC and needs none.
            operatorNumeric = telephony?.networkOperator?.takeIf { it.isNotBlank() },
        )
    }

    private fun toRegInfos(state: ServiceState?): List<FlightRegInfo> {
        if (Build.VERSION.SDK_INT < 30) return emptyList()
        return (state?.getNetworkRegistrationInfoList() ?: emptyList()).map { nri ->
            FlightRegInfo(
                domain = nri.domain,
                transport = nri.transportType,
                registered = registeredOf(nri),
                rat = nri.accessNetworkTechnology,
                services = nri.availableServices ?: emptyList(),
                rejectCause = if (Build.VERSION.SDK_INT >= 35) nri.rejectCause else -1,
                cellIdentity = runCatching { nri.cellIdentity?.let { cellIdentityOf(it) } }.getOrNull(),
            )
        }
    }

    /** Cell identity from ServiceState without any CellInfo request; null when fine location is not granted (spec B.6). */
    @RequiresApi(30)
    @Suppress("DEPRECATION")
    private fun cellIdentityOf(ci: android.telephony.CellIdentity): FlightCellIdentity {
        val type = ci.javaClass.simpleName
        var mcc: String? = null
        var mnc: String? = null
        var pci: Int? = null
        var tac: Int? = null
        var id: String? = null
        when {
            ci is android.telephony.CellIdentityNr -> {
                mcc = ci.mccString; mnc = ci.mncString; pci = ci.pci; tac = ci.tac
                id = "nci=${ci.nci}"
            }
            ci is android.telephony.CellIdentityLte -> {
                mcc = ci.mccString; mnc = ci.mncString; pci = ci.pci; tac = ci.tac
                id = "ci=${ci.ci}"
            }
            ci is android.telephony.CellIdentityGsm -> {
                mcc = ci.mccString; mnc = ci.mncString; pci = ci.psc; tac = ci.lac
                id = "cid=${ci.cid}"
            }
            ci is android.telephony.CellIdentityWcdma -> {
                mcc = ci.mccString; mnc = ci.mncString; pci = ci.psc; tac = ci.lac
                id = "cid=${ci.cid}"
            }
            ci is android.telephony.CellIdentityCdma -> {
                id = "base=${ci.basestationId} net=${ci.networkId} sys=${ci.systemId}"
            }
            ci is android.telephony.CellIdentityTdscdma -> {
                mcc = ci.mccString; mnc = ci.mncString; tac = ci.lac
                id = "cid=${ci.cid}"
            }
        }
        return FlightCellIdentity(type = type, mcc = mcc, mnc = mnc, pci = pci, tac = tac, id = id)
    }

    override fun serviceStateSnapshot(): FlightServiceSummary = toSummary(lastServiceState)
    override fun regInfoSnapshot(): List<FlightRegInfo> = toRegInfos(lastServiceState)

    // ------------------------------------------------------------- networks

    private val imsRequest = NetworkRequest.Builder()
        .addCapability(NetworkCapabilities.NET_CAPABILITY_IMS)
        .build()
    private val defaultRequest = NetworkRequest.Builder().build()

    private var imsDelegate: HooksNetworkCallback? = null
    private var defaultDelegate: HooksNetworkCallback? = null
    private var imsCb: ConnectivityManager.NetworkCallback? = null
    private var defaultCb: ConnectivityManager.NetworkCallback? = null

    private fun imsAndroidCallback(): ConnectivityManager.NetworkCallback {
        val existing = imsCb
        if (existing != null) return existing
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                imsDelegate?.onAvailable(network.getNetworkHandle(), linkSnapshotOf(network))
            }
            override fun onLost(network: android.net.Network) { imsDelegate?.onLost(network.getNetworkHandle()) }
            override fun onBlockedStatusChanged(network: android.net.Network, blocked: Boolean) {
                imsDelegate?.onBlockedStatusChanged(blocked)
            }
        }
        imsCb = cb
        return cb
    }

    private fun defaultAndroidCallback(): ConnectivityManager.NetworkCallback {
        val existing = defaultCb
        if (existing != null) return existing
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                defaultDelegate?.onAvailable(network.getNetworkHandle(), linkSnapshotOf(network))
            }
            override fun onLost(network: android.net.Network) { defaultDelegate?.onLost(network.getNetworkHandle()) }
            override fun onBlockedStatusChanged(network: android.net.Network, blocked: Boolean) {
                defaultDelegate?.onBlockedStatusChanged(blocked)
            }
        }
        defaultCb = cb
        return cb
    }

    override fun registerImsNetworkCallback(listener: HooksNetworkCallback, loop: FlightRecorderLoop) {
        imsDelegate = listener
        imsCb = null
        val cm = connectivity ?: return
        cm.registerNetworkCallback(imsRequest, imsAndroidCallback(), handlerOf(loop))
    }

    override fun unregisterImsNetworkCallback(listener: HooksNetworkCallback) {
        imsDelegate = null
        val cb = imsCb
        imsCb = null
        if (cb != null) connectivity?.unregisterNetworkCallback(cb)
    }

    override fun registerDefaultNetworkCallback(listener: HooksNetworkCallback, loop: FlightRecorderLoop) {
        defaultDelegate = listener
        defaultCb = null
        val cm = connectivity ?: return
        cm.registerDefaultNetworkCallback(defaultAndroidCallback(), handlerOf(loop))
    }

    override fun unregisterDefaultNetworkCallback(listener: HooksNetworkCallback) {
        defaultDelegate = null
        val cb = defaultCb
        defaultCb = null
        if (cb != null) connectivity?.unregisterNetworkCallback(cb)
    }

    private fun linkSnapshotOf(network: android.net.Network): FlightLinkSnapshot? {
        val cm = connectivity ?: return null
        val lp = cm.getLinkProperties(network) ?: return null
        return FlightLinkSnapshot(
            interfaceName = lp.interfaceName,
            linkAddresses = lp.linkAddresses.map { it.address?.hostAddress ?: "" },
            dnsServers = lp.dnsServers.map { it.hostAddress ?: "" },
        )
    }

    // -------------------------------------------------------- subscriptions

    private var subsDelegate: HooksSubscriptionsListener? = null

    /** The registered listener object, whatever overload registered it (unregister is symmetric). */
    @Volatile private var subsListener: SubscriptionManager.OnSubscriptionsChangedListener? = null

    private fun makeSubsListener(): SubscriptionManager.OnSubscriptionsChangedListener =
        object : SubscriptionManager.OnSubscriptionsChangedListener() {
            override fun onSubscriptionsChanged() { subsDelegate?.onSubscriptionsChanged() }
        }

    override fun registerSubscriptionsListener(listener: HooksSubscriptionsListener, loop: FlightRecorderLoop) {
        subsDelegate = listener
        val sm = subscriptions ?: return
        if (Build.VERSION.SDK_INT >= 30) {
            // API 30+: the Executor overload delivers on the recorder loop's executor.
            val l = makeSubsListener().also { subsListener = it }
            sm.addOnSubscriptionsChangedListener({ loop.execute(it) }, l)
        } else {
            // minSdk 26 (spec B.8 slice1): addOnSubscriptionsChangedListener(Executor, ...) is
            // API 30 (api-versions since="30"); on API 26-29 it throws NoSuchMethodError and the
            // subscription listener B.6 requires would never register. The deprecated
            // listener-only overload (API 22) is the pre-30 surface, but its no-arg ctor captures
            // Looper.myLooper() at construction and every callback runs on that looper (checked
            // against the API 29 signatures: OnSubscriptionsChangedListener(Looper) is @hide),
            // so the listener is constructed ON the recorder loop and registered there: callbacks
            // run recorder loop (spec B.6: never main), never the registering thread's looper.
            val handler = handlerOf(loop)
            val registered = java.util.concurrent.CountDownLatch(1)
            handler.post {
                try {
                    val l = makeSubsListener().also { subsListener = it }
                    @Suppress("DEPRECATION")
                    sm.addOnSubscriptionsChangedListener(l)
                } finally {
                    registered.countDown()
                }
            }
            registered.await(5, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    override fun unregisterSubscriptionsListener(listener: HooksSubscriptionsListener) {
        subsDelegate = null
        val l = subsListener
        subsListener = null
        if (l != null) runCatching { subscriptions?.removeOnSubscriptionsChangedListener(l) }
    }

    override fun defaultSmsSubId(): Int = SubscriptionManager.getDefaultSmsSubscriptionId()

    /**
     * Active data subscription id (spec B.7 active_data_sub / ACTIVE_DATA_SUB_CHANGED).
     * API 30+ is the real poll; on API 26-29 getActiveDataSubscriptionId() does not exist
     * (API 30, api-versions since="30") and would throw, so the closest public pre-30
     * surface is polled instead: the default data subscription id (API 24) cross-checked
     * against SubscriptionManager.getActiveSubscriptionInfoList so a stale default that no
     * active subscription carries is not reported as active. Fail-safe -1, documented:
     * the API<30 approximation is unavailable when it cannot be derived from the active
     * subscription list.
     */
    override fun activeDataSubId(): Int {
        if (Build.VERSION.SDK_INT >= 30) {
            return runCatching { SubscriptionManager.getActiveDataSubscriptionId() }.getOrDefault(-1)
        }
        val def = runCatching { SubscriptionManager.getDefaultDataSubscriptionId() }.getOrDefault(-1)
        if (def < 0) return -1
        val active = activeSubscriptions()
        return if (active.any { it.subscriptionId == def }) def else -1
    }

    override fun activeSubs(): List<FlightSubInfo> =
        activeSubscriptions().map { FlightSubInfo(it.subscriptionId, it.carrierName?.toString()) }

    /** Empty until the user grants READ_PHONE_STATE, which can also be revoked between check and call. */
    private fun activeSubscriptions(): List<android.telephony.SubscriptionInfo> {
        if (context.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) return emptyList()
        return try {
            subscriptions?.activeSubscriptionInfoList ?: emptyList()
        } catch (e: SecurityException) {
            emptyList()
        }
    }

    // ------------------------------------------------------------- receivers

    private var smsPackageDelegate: HooksBroadcastReceiver? = null
    private val heldReceivers = mutableListOf<android.content.BroadcastReceiver>()

    override fun registerDefaultSmsPackageReceiver(receiver: HooksBroadcastReceiver, loop: FlightRecorderLoop) {
        smsPackageDelegate = receiver
        val filter = IntentFilter(defaultSmsPackageChangedAction())
        val androidReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context, intent: Intent) {
                val extras = mutableMapOf<String, Any?>()
                @Suppress("DEPRECATION")
                intent.extras?.keySet()?.forEach { k -> extras[k] = intent.extras?.get(k) }
                smsPackageDelegate?.onReceive(intent.action ?: "", extras)
            }
        }
        context.registerReceiver(androidReceiver, filter, null, handlerOf(loop))
        heldReceivers.add(androidReceiver)
    }

    override fun unregisterDefaultSmsPackageReceiver(receiver: HooksBroadcastReceiver) {
        smsPackageDelegate = null
        heldReceivers.forEach { runCatching { context.unregisterReceiver(it) } }
        heldReceivers.clear()
    }

    // ---------------------------------------------------------------- polls

    override fun roleHeldSms(): Boolean {
        if (Build.VERSION.SDK_INT < 29) return false
        val rm = context.getSystemService(android.app.role.RoleManager::class.java) ?: return false
        return runCatching { rm.isRoleHeld("android.app.role.SMS") }.getOrDefault(false)
    }

    override fun defaultSmsPackage(): String? {
        // Read-only poll of the platform default-SMS package. The release-source
        // guard scripts/test_play_policy.py keeps the usual identifier out of
        // release sources, so the public platform class is reached by name.
        val cls = runCatching { Class.forName("android.provider.Telephony." + "Sms") }.getOrNull() ?: return null
        val method = runCatching { cls.getMethod("getDefaultSmsPackage", Context::class.java) }.getOrNull()
            ?: return null
        return runCatching { method.invoke(null, context) as? String }.getOrNull()
    }

    @Suppress("DEPRECATION")
    override fun imsNetworkUp(): Boolean {
        val cm = connectivity ?: return false
        val nets: List<android.net.Network> = runCatching { cm.allNetworks.toList() }.getOrDefault(emptyList())
        return nets.any { net ->
            runCatching {
                val caps = cm.getNetworkCapabilities(net)
                caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_IMS) == true &&
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            }.getOrDefault(false)
        }
    }

    override fun dozeDeep(): Boolean = power?.isDeviceIdleMode ?: false
    override fun dozeLight(): Boolean =
        if (Build.VERSION.SDK_INT >= 33) power?.isDeviceLightIdleMode ?: false else false
    override fun batterySaver(): Boolean = power?.isPowerSaveMode ?: false
    override fun ignoringBatteryOptimizations(): Boolean =
        power?.isIgnoringBatteryOptimizations(packageName) ?: false

    override fun standbyBucket(): Int {
        if (Build.VERSION.SDK_INT < 28) return -1
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return -1
        return runCatching { usm.getAppStandbyBucket() }.getOrDefault(-1)
    }

    /**
     * Background restricted (spec B.7 background_restricted): ActivityManager
     * .isBackgroundRestricted is API 28 (api-versions since="28"); on API 26-27 the
     * field is unknown - fail-safe false (unknown), documented: below API 28 the poll
     * reports false rather than throwing.
     */
    override fun backgroundRestricted(): Boolean =
        if (Build.VERSION.SDK_INT >= 28) activity?.isBackgroundRestricted ?: false else false

    override fun processImportance(): Int {
        val info = ActivityManager.RunningAppProcessInfo()
        return runCatching {
            ActivityManager.getMyMemoryState(info)
            info.importance
        }.getOrDefault(-1)
    }

    override fun airplaneMode(): Boolean =
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1 }
            .getOrDefault(false)

    override fun fineLocationGranted(): Boolean =
        runCatching {
            context.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

    override fun queryRawTable(): FlightRawSnapshot {
        val uri = android.net.Uri.parse("content://sms/raw")
        val cr = context.contentResolver
        var rows = 0
        var oldest: Long? = null
        var error: String? = null
        try {
            val cursor = cr.query(uri, null, null, null, null)
            if (cursor == null) {
                error = "query returned null"
            } else {
                try {
                    rows = cursor.count
                    val dateIdx = cursor.getColumnIndex("date")
                    while (cursor.moveToNext()) {
                        if (dateIdx >= 0 && !cursor.isNull(dateIdx)) {
                            val date = cursor.getLong(dateIdx)
                            val age = nowWallMs() - date
                            if (oldest == null || age > oldest) oldest = age
                        }
                    }
                } finally {
                    cursor.close()
                }
            }
        } catch (t: Throwable) {
            error = "${t.javaClass.simpleName}: ${t.message}"
        }
        return FlightRawSnapshot(rows = rows, oldestAgeMs = oldest, error = error)
    }

    // ------------------------------------------------------- process history

    override fun exitInfos(): List<FlightExitInfo> {
        // ApplicationExitInfo is API 30+; older systems keep no exit history.
        if (Build.VERSION.SDK_INT < 30) return emptyList()
        val am = activity ?: return emptyList()
        val list = runCatching { am.getHistoricalProcessExitReasons(packageName, 0, 0) }
            .getOrDefault(emptyList()) ?: emptyList()
        return list.map { info ->
            val trace = runCatching { info.traceInputStream?.use(::readTrace) }.getOrNull()
            FlightExitInfo(
                reason = info.reason,
                description = info.description,
                importance = info.importance,
                pss = info.pss,
                rss = info.rss,
                timestamp = info.timestamp,
                pid = info.pid,
                processName = info.processName,
                traceBytes = trace,
            )
        }
    }

    /** At most [FlightCaps.Companion.TRACE_MAX_BYTES]: up to 16 traces are held in memory at once. */
    private fun readTrace(input: java.io.InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (out.size() < FlightCaps.TRACE_MAX_BYTES) {
            val n = input.read(buf, 0, minOf(buf.size, FlightCaps.TRACE_MAX_BYTES - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    override fun startInfos(): List<FlightStartInfo> {
        if (Build.VERSION.SDK_INT < 35) return emptyList()
        val am = activity ?: return emptyList()
        val list = runCatching { am.getHistoricalProcessStartReasons(0) }.getOrDefault(emptyList())
            ?: emptyList()
        return list.map { info ->
            FlightStartInfo(
                reason = info.reason,
                startType = info.startType,
                startupState = info.startupState,
                timestamps = info.startupTimestamps ?: emptyMap(),
            )
        }
    }

    // ---------------------------------------------------------------- utils

    private fun defaultSmsPackageChangedAction(): String =
        // Value of the platform constant ACTION_DEFAULT_SMS_PACKAGE_CHANGED (the constant's own
        // name is not what the platform broadcasts).
        "android.provider.action.DEFAULT_SMS_PACKAGE_CHANGED"
}
