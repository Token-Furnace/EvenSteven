package org.evensteven.phone.flightrecorder

import android.content.Context
import org.evensteven.flightrecorder.FlightCaps
import org.evensteven.flightrecorder.FlightClock
import org.evensteven.flightrecorder.FlightCode
import org.evensteven.flightrecorder.FlightEvent
import org.evensteven.flightrecorder.FlightFsync
import org.evensteven.flightrecorder.FlightSource
import org.evensteven.flightrecorder.FlightWall
import org.evensteven.flightrecorder.FlightWriter
import org.evensteven.flightrecorder.FileSequenceStore
import org.evensteven.flightrecorder.HeartbeatCode
import org.evensteven.flightrecorder.ImsNetCode
import org.evensteven.flightrecorder.ProcCode
import org.evensteven.flightrecorder.RadioDisplayCode
import org.evensteven.flightrecorder.RadioServiceCode
import org.evensteven.flightrecorder.RecorderCode
import org.evensteven.flightrecorder.RoleCode
import org.evensteven.flightrecorder.SmsRxCode
import org.evensteven.flightrecorder.SubCode
import java.io.File
import java.util.ServiceLoader

/**
 * FlightRecorderHooks app side of slice 1 (issue #744 spec B.6/B.7/B.8).
 *
 * The seam the rest of the app (and the smsRoleProof receive path) calls:
 *
 * ```
 * FlightRecorderHooks.recording               // @Volatile mode gate
 * FlightRecorderHooks.record(event)           // one recorder entry point
 * FlightRecorderHooks.noteSmsRxDeliver(monoMs)
 * ```
 *
 * Mode off: the entry points are one @Volatile boolean check and nothing else
 * exists - no TelephonyCallback, no NetworkCallback, no receiver, no timer,
 * no file handle, no thread (spec B.6). Mode on: every registration happens
 * in [start] and is unregistered in [stop]; listener callbacks run on the
 * recorder loop, never on main.
 */
object FlightRecorderHooks {

    // ------------------------------------------------------------- seam gate

    /** True while the runtime debug mode (and with it the recorder) is on. */
    @Volatile
    var recording: Boolean = false

    private const val HEARTBEAT_MS: Long = 60_000L
    private const val DEFAULT_QUIET_MINUTES: Long = 30L
    private const val PROC_POWER_KEPT: Int = 5

    // ------------------------------------------------------------- internals

    private var platform: FlightPlatform? = null
    internal var testPlatform: FlightPlatform? = null
    private var loop: FlightRecorderLoop? = null
    private var writer: FlightWriter? = null
    private var heartbeatCancellable: FlightCancellable? = null
    private var context: Context? = null
    private var extraReceivers: List<FlightRecorderExtraSmsReceivers> = emptyList()

    private val telephonyListener = object : HooksTelephonyCallback {
        override fun onServiceStateChanged(summary: FlightServiceSummary, regInfos: List<FlightRegInfo>) {
            serviceSummary = summary
            val changed = lastRegInfos?.let { it != regInfos } ?: true
            lastRegInfos = regInfos
            emitRadioService(summary, regInfos, changed)
        }
        override fun onDisplayInfoChanged(info: FlightDisplayInfo) {
            emit(
                src = FlightSource.RADIO_DISPLAY,
                code = RadioDisplayCode.DISPLAY_INFO_CHANGED,
                f = mapOf(
                    "network_type" to info.networkType,
                    "override_network_type" to info.overrideNetworkType,
                    "roaming" to info.roaming,
                ),
            )
        }
    }

    private val subscriptionsListener = object : HooksSubscriptionsListener {
        override fun onSubscriptionsChanged() {
            val subs = platform?.activeSubs() ?: emptyList()
            emit(
                src = FlightSource.SUB,
                code = SubCode.SUBSCRIPTIONS_CHANGED,
                f = mapOf(
                    "subs" to subs.map { it.subscriptionId },
                    "carriers" to subs.map { it.carrierName },
                    "count" to subs.size,
                ),
            )
            val smsSub = platform?.defaultSmsSubId() ?: -1
            if (smsSub != lastDefaultSmsSub) {
                lastDefaultSmsSub = smsSub
                emit(
                    src = FlightSource.SUB,
                    code = SubCode.DEFAULT_SMS_SUB_CHANGED,
                    f = mapOf("default_sms_sub" to smsSub),
                )
            }
            val dataSub = platform?.activeDataSubId() ?: -1
            if (dataSub != lastActiveDataSub) {
                lastActiveDataSub = dataSub
                emit(
                    src = FlightSource.SUB,
                    code = SubCode.ACTIVE_DATA_SUB_CHANGED,
                    f = mapOf("active_data_sub" to dataSub),
                )
            }
        }
    }

    private val imsNetworkListener = object : HooksNetworkCallback {
        override fun onAvailable(netHandle: Long, link: FlightLinkSnapshot?) {
            imsUp = true
            emit(
                src = FlightSource.IMS_NET,
                code = ImsNetCode.NET_IMS_UP,
                f = mapOf(
                    "net" to netHandle,
                    "iface" to link?.interfaceName,
                    "addresses" to (link?.linkAddresses ?: emptyList<String>()),
                    "dns" to (link?.dnsServers ?: emptyList<String>()),
                ),
            )
        }
        override fun onLost(netHandle: Long) {
            imsUp = false
            emit(
                src = FlightSource.IMS_NET,
                code = ImsNetCode.NET_IMS_LOST,
                f = mapOf("net" to netHandle),
            )
        }
        override fun onBlockedStatusChanged(blocked: Boolean) { imsBlocked = blocked }
    }

    private val defaultNetworkListener = object : HooksNetworkCallback {
        override fun onAvailable(netHandle: Long, link: FlightLinkSnapshot?) { defaultNet = netHandle }
        override fun onLost(netHandle: Long) { defaultNet = null }
        override fun onBlockedStatusChanged(blocked: Boolean) { defaultBlocked = blocked }
    }

    private val smsPackageReceiver = object : HooksBroadcastReceiver {
        override fun onReceive(action: String, extras: Map<String, Any?>) {
            val pkg = extras["android.telephony.extra.PACKAGE_NAME"] as? String
            lastDefaultSmsPackage = pkg
            emit(
                src = FlightSource.ROLE,
                code = RoleCode.DEFAULT_SMS_PACKAGE_CHANGED,
                f = mapOf(
                    "action" to action,
                    "package" to pkg,
                    "is_default_sms_app" to extras["android.telephony.extra.IS_DEFAULT_SMS_APP"],
                    "extra_names" to extras.keys.toList(),
                ),
            )
        }
    }

    @Volatile private var serviceSummary: FlightServiceSummary? = null
    @Volatile private var imsUp: Boolean? = null
    @Volatile private var imsBlocked: Boolean = false
    @Volatile private var defaultNet: Long? = null
    @Volatile private var defaultBlocked: Boolean = false
    @Volatile private var lastDefaultSmsSub: Int = -2
    @Volatile private var lastActiveDataSub: Int = -2
    @Volatile private var lastRoleHeld: Boolean? = null
    @Volatile private var lastDefaultSmsPackage: String? = null
    @Volatile private var lastRegInfos: List<FlightRegInfo>? = null
    @Volatile private var lastRxMonoMs: Long? = null
    @Volatile private var lastTxOkMonoMs: Long? = null
    @Volatile private var lastBeatMonoMs: Long = 0L
    @Volatile private var processStartRecorded: Boolean = false

    private val procPowerRing = ArrayDeque<Map<String, Any?>>()

    // ------------------------------------------------------------- seam API

    /**
     * One recorder entry point (spec B.6): mode off is a single boolean check.
     * [FlightEvent.seq] is stamped by the writer's store; callers must not
     * pre-assign it.
     */
    fun record(e: FlightEvent) {
        if (!recording) return
        val w = writer ?: return
        val isRx = e.src == FlightSource.SMS_RX
        if (isRx && e.code != SmsRxCode.DELIVER_INTENT) buildStateRecord("sms-rx")
        else if (isStateTrigger(e)) buildStateRecord("event")
        val stamped = w.offerStamped(e.copy(seq = 0L))
        if (isRx && e.code == SmsRxCode.DELIVER_INTENT) buildStateRecord("sms-deliver")
        afterRecorded(stamped ?: e)
    }

    /** Boot id consistent across every record: BOOT_COUNT first, derived id only as fallback (spec B.2). */
    fun currentBootId(): Long {
        val p = platform ?: testPlatform
        if (p != null) return p.bootId()
        val deltaMs = System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime()
        return kotlin.math.round(deltaMs / 10000.0).toLong()
    }

    /** The recorder loop as an android Handler, for registrations that take one (never main). */
    fun recorderHandler(): android.os.Handler? {
        val l = loop ?: return null
        val p = platform ?: testPlatform ?: return null
        return p.handlerFor(l)
    }

    /** The SMS_DELIVER arrival, stamped by the receive path first thing in onReceive. */
    fun noteSmsRxDeliver(monoMs: Long) {
        if (!recording) return
        lastRxMonoMs = monoMs
        // No state record here: DELIVER_INTENT's own record() builds it inline right
        // after the offer, so the intent's first line is never raced by a heartbeat.
    }

    // ------------------------------------------------------------- lifecycle

    fun start(context: Context?) {
        if (recording) return
        this.context = context
        val p = platform ?: (testPlatform ?: RealFlightPlatform(context!!)).also { platform = it }
        val l = p.createRecorderLoop("flightrecorder-hooks")
        loop = l
        val dir = p.filesDir
        writer = FlightWriter(
            directory = dir,
            boot = p.bootId(),
            pid = p.pid(),
            sequenceStore = FileSequenceStore(File(dir, "seq.store")),
            clock = FlightClock { p.nowWallMs() },
            monoClock = { p.nowMonoMs() },
            fsync = FlightFsync.real,
            caps = FlightCaps.DEFAULT,
        ).also { it.start() }
        lastBeatMonoMs = p.nowMonoMs()
        // Nothing-arrived case: sinceRxMs starts at recorder start so QUIET can fire
        // before the first SMS was ever recorded (spec B.7).
        lastRxMonoMs = p.nowMonoMs()
        heartbeatCancellable = l.postDelayed({ beat() }, HEARTBEAT_MS)

        recording = true
        registerListeners(p, l)
        loadExtraSmsReceivers(context)
        recordProcessStart(p)
        recordExitHistory(p)
    }

    fun stop() {
        if (!recording) return
        recording = false
        unregisterListeners()
        unloadExtraSmsReceivers()
        heartbeatCancellable?.cancel()
        heartbeatCancellable = null
        loop?.quit()
        loop = null
        writer?.stop()
        writer = null
        platform = null
    }

    // ------------------------------------------------------------- listeners

    private fun registerListeners(p: FlightPlatform, l: FlightRecorderLoop) {
        runCatching { p.registerTelephonyCallback(telephonyListener, l) }
        runCatching { p.registerImsNetworkCallback(imsNetworkListener, l) }
        runCatching { p.registerDefaultNetworkCallback(defaultNetworkListener, l) }
        runCatching { p.registerSubscriptionsListener(subscriptionsListener, l) }
        runCatching { p.registerDefaultSmsPackageReceiver(smsPackageReceiver, l) }
    }

    private fun unregisterListeners() {
        val p = platform ?: return
        runCatching { p.unregisterTelephonyCallback(telephonyListener) }
        runCatching { p.unregisterImsNetworkCallback(imsNetworkListener) }
        runCatching { p.unregisterDefaultNetworkCallback(defaultNetworkListener) }
        runCatching { p.unregisterSubscriptionsListener(subscriptionsListener) }
        runCatching { p.unregisterDefaultSmsPackageReceiver(smsPackageReceiver) }
    }

    private fun loadExtraSmsReceivers(context: Context?) {
        if (context == null) return
        val impls = runCatching {
            ServiceLoader.load(FlightRecorderExtraSmsReceivers::class.java, context.classLoader).toList()
        }.getOrDefault(emptyList())
        extraReceivers = impls
        impls.forEach { runCatching { it.register(context, this) } }
    }

    private fun unloadExtraSmsReceivers() {
        val ctx = context ?: return
        extraReceivers.forEach { runCatching { it.unregister(ctx, this) } }
        extraReceivers = emptyList()
    }

    // ------------------------------------------------------------- recording

    private fun emit(
        src: FlightSource,
        code: FlightCode,
        f: Map<String, Any?> = emptyMap(),
        sub: Int? = null,
        slot: Int? = null,
        id: String? = null,
    ) {
        val p = platform ?: return
        val e = FlightEvent(
            seq = 0L,
            wall = FlightWall.formatUtcMs(p.nowWallMs()),
            mono = p.nowMonoMs(),
            boot = p.bootId(),
            pid = p.pid(),
            src = src,
            code = code,
            sub = sub,
            slot = slot,
            id = id,
            f = f,
        )
        val w = writer ?: return
        if (isStateTrigger(e)) buildStateRecord("event") // inline before the offer: ordering is deterministic
        val stamped = w.offerStamped(e)
        afterRecorded(stamped ?: e)
    }

    private fun afterRecorded(e: FlightEvent) {
        when {
            e.src == FlightSource.SMS_RX && e.code == SmsRxCode.DELIVER_INTENT -> {
                lastRxMonoMs = e.mono
            }
            e.src == FlightSource.SMS_TX -> lastTxOkMonoMs = e.mono
        }
        if (e.src == FlightSource.PROC || e.src == FlightSource.POWER) {
            synchronized(procPowerRing) {
                procPowerRing.addLast(eventSummary(e))
                while (procPowerRing.size > PROC_POWER_KEPT) procPowerRing.removeFirst()
            }
        }
    }

    /** One proc/power event in full (spec B.7 QUIET carries the last five, complete). */
    private fun eventSummary(e: FlightEvent): Map<String, Any?> = mapOf(
        "v" to e.v,
        "seq" to e.seq,
        "wall" to e.wall,
        "mono" to e.mono,
        "boot" to e.boot,
        "pid" to e.pid,
        "src" to e.src.wire,
        "code" to e.code.toString(),
        "sub" to e.sub,
        "slot" to e.slot,
        "id" to e.id,
        "f" to e.f,
    )

    private fun isStateTrigger(e: FlightEvent): Boolean = when {
        e.src == FlightSource.RADIO_SERVICE || e.src == FlightSource.POWER || e.src == FlightSource.PROC -> true
        e.src == FlightSource.RECORDER && e.code == RecorderCode.PROCESS_START -> true
        else -> false
    }

    private fun emitRadioService(summary: FlightServiceSummary, regInfos: List<FlightRegInfo>, changed: Boolean) {
        emit(
            src = FlightSource.RADIO_SERVICE,
            code = RadioServiceCode.STATE_CHANGED,
            f = mapOf(
                "voice_registered" to summary.voiceRegistered,
                "data_registered" to summary.dataRegistered,
                "rat" to summary.rat,
                "sms_service" to summary.smsAvailable,
                "roaming" to summary.roaming,
                "reject_cause" to summary.rejectCause,
                "operator" to summary.operatorNumeric,
            ),
        )
        if (changed) {
            emit(
                src = FlightSource.RADIO_SERVICE,
                code = RadioServiceCode.REG_INFO_CHANGED,
                f = mapOf(
                    "infos" to regInfos.map {
                        mapOf(
                            "domain" to it.domain,
                            "transport" to it.transport,
                            "registered" to it.registered,
                            "rat" to it.rat,
                            "services" to it.services,
                            "reject_cause" to it.rejectCause,
                        )
                    },
                ),
            )
        }
    }

    // ------------------------------------------------------------- heartbeat

    private fun beat() {
        if (!recording) return
        rolePollAtHeartbeat()
        buildStateRecord("timer")
        val l = loop ?: return
        heartbeatCancellable = l.postDelayed({ beat() }, HEARTBEAT_MS)
    }

    /** isRoleHeld has no change listener without OBSERVE_ROLE_HOLDERS: poll at heartbeat (spec A.1 row 68). */
    private fun rolePollAtHeartbeat() {
        val p = platform ?: return
        val held = runCatching { p.roleHeldSms() }.getOrDefault(false)
        if (held != lastRoleHeld) {
            lastRoleHeld = held
            emit(
                src = FlightSource.ROLE,
                code = if (held) RoleCode.ROLE_HELD else RoleCode.ROLE_LOST,
                f = mapOf("role_held" to held),
            )
        }
        val pkg = runCatching { p.defaultSmsPackage() }.getOrNull()
        if (pkg != lastDefaultSmsPackage) {
            lastDefaultSmsPackage = pkg
            emit(
                src = FlightSource.ROLE,
                code = RoleCode.DEFAULT_SMS_PACKAGE_CHANGED,
                f = mapOf("package" to pkg, "is_self" to (pkg == p.packageName)),
            )
        }
    }

    private fun buildStateRecord(trigger: String) {
        val p = platform ?: return
        val w = writer ?: return
        val nowMono = p.nowMonoMs()
        val gapMs = nowMono - lastBeatMonoMs
        lastBeatMonoMs = nowMono
        val service = serviceSummary ?: runCatching { p.serviceStateSnapshot() }.getOrNull()
        val ps = service ?: FlightServiceSummary()
        val raw = runCatching { p.queryRawTable() }.getOrNull() ?: FlightRawSnapshot(0, null, "poll failed")
        val drops = w.droppedCount()
        val sinceRx = lastRxMonoMs?.let { nowMono - it }
        val sinceTxOk = lastTxOkMonoMs?.let { nowMono - it }
        val quiet = quietConditionHolds(p, service, sinceRx)
        val code = if (quiet) HeartbeatCode.QUIET else HeartbeatCode.BEAT
        val f = mutableMapOf<String, Any?>(
            "trigger" to trigger,
            "gap_ms" to gapMs,
            "voice_registered" to ps.voiceRegistered,
            "data_registered" to ps.dataRegistered,
            "rat" to ps.rat,
            "sms_service" to ps.smsAvailable,
            "ims_up" to imsUp,
            "role_held" to runCatching { p.roleHeldSms() }.getOrDefault(false),
            "default_sms_sub" to runCatching { p.defaultSmsSubId() }.getOrDefault(-1),
            "default_sms_package" to runCatching { p.defaultSmsPackage() }.getOrNull(),
            "doze_deep" to p.dozeDeep(),
            "doze_light" to p.dozeLight(),
            "battery_saver" to p.batterySaver(),
            "standby_bucket" to p.standbyBucket(),
            "background_restricted" to p.backgroundRestricted(),
            "exempt_battery_opt" to p.ignoringBatteryOptimizations(),
            "proc_importance" to p.processImportance(),
            "raw_rows" to raw.rows,
            "raw_oldest_age_ms" to raw.oldestAgeMs,
            "raw_error" to raw.error,
            "since_last_rx_ms" to sinceRx,
            "since_last_tx_ok_ms" to sinceTxOk,
            "drops" to drops,
        )
        if (quiet) {
            synchronized(procPowerRing) {
                f["proc_power_last"] = procPowerRing.toList()
            }
        }
        emit(src = FlightSource.HEARTBEAT, code = code, f = f)
    }

    private fun quietConditionHolds(p: FlightPlatform, service: FlightServiceSummary?, sinceRxMs: Long?): Boolean {
        if (sinceRxMs == null) return false
        if (sinceRxMs < DEFAULT_QUIET_MINUTES * 60_000L) return false
        val psRegistered = service?.dataRegistered == true
        if (!psRegistered) return false
        if (imsUp != true) return false
        if (runCatching { p.roleHeldSms() }.getOrDefault(false) != true) return false
        if (p.airplaneMode()) return false
        return true
    }

    // ------------------------------------------------------- process records

    private fun recordProcessStart(p: FlightPlatform) {
        if (processStartRecorded) return
        processStartRecorded = true
        val infos = runCatching { p.startInfos() }.getOrDefault(emptyList())
        val mine = infos.firstOrNull()
        val f = mutableMapOf<String, Any?>(
            "start_reason" to mine?.reason,
            "start_type" to mine?.startType,
            "startup_state" to mine?.startupState,
            "timestamps" to (mine?.timestamps ?: emptyMap<Int, Long>()),
        )
        emit(
            src = FlightSource.RECORDER,
            code = RecorderCode.PROCESS_START,
            f = f.filterValues { it != null },
        )
    }

    private fun recordExitHistory(p: FlightPlatform) {
        val dir = p.filesDir
        val stateFile = File(dir, "procstate")
        val lastSeen = runCatching { stateFile.readText().trim().toLong() }.getOrDefault(0L)
        val infos = runCatching { p.exitInfos() }.getOrDefault(emptyList())
        val news = infos.filter { it.timestamp > lastSeen }
        var maxSeen = lastSeen
        infos.forEach { if (it.timestamp > maxSeen) maxSeen = it.timestamp }
        // oldest first: chronological proc/EXIT records
        news.reversed().forEach { info ->
            val traceName = saveTrace(p, info)
            val f = mutableMapOf<String, Any?>(
                "reason" to info.reason,
                "description" to info.description,
                "importance" to info.importance,
                "pss" to info.pss,
                "rss" to info.rss,
                "timestamp" to info.timestamp,
                "pid" to info.pid,
                "process" to info.processName,
            )
            if (traceName != null) f["trace"] = traceName
            emit(src = FlightSource.PROC, code = ProcCode.EXIT, f = f)
        }
        runCatching { stateFile.writeText(maxSeen.toString()) }
    }

    private fun saveTrace(p: FlightPlatform, info: FlightExitInfo): String? {
        val bytes = info.traceBytes ?: return null
        if (bytes.isEmpty()) return null
        val anr = info.reason == android.app.ApplicationExitInfo.REASON_ANR
        val tombstone = info.reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE
        if (!anr && !tombstone) return null
        val name = "exit-${info.timestamp}-${info.pid}.trace"
        val file = File(p.filesDir, name)
        try {
            file.writeBytes(bytes)
        } catch (t: Throwable) {
            return null
        }
        return name
    }
}
