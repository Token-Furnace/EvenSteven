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
            refreshSnapshot()
            emitRadioService(summary, regInfos, changed)
        }
        override fun onDisplayInfoChanged(info: FlightDisplayInfo) {
            refreshSnapshot()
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
            refreshSnapshot()
            val snap = stateSnapshot
            val subs = snap?.activeSubs ?: emptyList()
            emit(
                src = FlightSource.SUB,
                code = SubCode.SUBSCRIPTIONS_CHANGED,
                f = mapOf(
                    "subs" to subs.map { it.subscriptionId },
                    "carriers" to subs.map { it.carrierName },
                    "count" to subs.size,
                ),
            )
            val smsSub = snap?.defaultSmsSub ?: -1
            if (smsSub != lastDefaultSmsSub) {
                lastDefaultSmsSub = smsSub
                emit(
                    src = FlightSource.SUB,
                    code = SubCode.DEFAULT_SMS_SUB_CHANGED,
                    f = mapOf("default_sms_sub" to smsSub),
                )
            }
            val dataSub = snap?.activeDataSub ?: -1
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
            refreshSnapshot()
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
            refreshSnapshot()
            emit(
                src = FlightSource.IMS_NET,
                code = ImsNetCode.NET_IMS_LOST,
                f = mapOf("net" to netHandle),
            )
        }
        override fun onBlockedStatusChanged(blocked: Boolean) { imsBlocked = blocked; refreshSnapshot() }
    }

    private val defaultNetworkListener = object : HooksNetworkCallback {
        override fun onAvailable(netHandle: Long, link: FlightLinkSnapshot?) { defaultNet = netHandle; refreshSnapshot() }
        override fun onLost(netHandle: Long) { defaultNet = null; refreshSnapshot() }
        override fun onBlockedStatusChanged(blocked: Boolean) { defaultBlocked = blocked; refreshSnapshot() }
    }

    private val smsPackageReceiver = object : HooksBroadcastReceiver {
        override fun onReceive(action: String, extras: Map<String, Any?>) {
            refreshSnapshot()
            val pkg = stateSnapshot?.defaultSmsPackage
            lastDefaultSmsPackage = pkg
            emit(
                src = FlightSource.ROLE,
                code = RoleCode.DEFAULT_SMS_PACKAGE_CHANGED,
                f = mapOf(
                    "action" to action,
                    "package" to recorded(pkg),
                    "is_default_sms_app" to extras[FlightSmsStateReader.KEY_IS_DEFAULT_APP],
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
    @Volatile private var lastDefaultSmsPackage: FlightSmsPackage? = null
    @Volatile private var lastRegInfos: List<FlightRegInfo>? = null
    @Volatile private var lastRxMonoMs: Long? = null
    @Volatile private var lastTxOkMonoMs: Long? = null
    @Volatile private var lastBeatMonoMs: Long = 0L
    @Volatile private var processStartRecorded: Boolean = false
    @Volatile private var bootIdCached: Long? = null

    private val procPowerRing = ArrayDeque<FlightEvent>()

    /**
     * Cached poll snapshot (spec B.6/B.7): every binder/content-provider poll the
     * state records need lives HERE, refreshed asynchronously on the recorder
     * loop only, so the receive path (caller threads) never blocks on a poll.
     * [record]/[emit] attach a copy synchronously - one @Volatile read, no
     * ContentResolver query, no binder call. Refresh triggers: the heartbeat
     * tick (every 60 s), every listener callback, and service-state/power/
     * process events.
     */
    @Volatile private var stateSnapshot: StateSnapshot? = null

    private data class StateSnapshot(
        /** Null: this build or platform cannot say; recorded as unavailable, not as "not held". */
        val roleHeld: Boolean? = null,
        val defaultSmsPackage: FlightSmsPackage? = null,
        val defaultSmsSub: Int = -1,
        val activeDataSub: Int = -1,
        val activeSubs: List<FlightSubInfo> = emptyList(),
        val servicePoll: FlightServiceSummary? = null,
        val regInfosPoll: List<FlightRegInfo> = emptyList(),
        val imsUpPoll: Boolean = false,
        val dozeDeep: Boolean = false,
        val dozeLight: Boolean = false,
        val batterySaver: Boolean = false,
        val standbyBucket: Int = -1,
        val backgroundRestricted: Boolean = false,
        val exemptBatteryOpt: Boolean = false,
        val procImportance: Int = -1,
        val airplane: Boolean = false,
        val raw: FlightRawSnapshot = FlightRawSnapshot.UNAVAILABLE,
        val procStartMonoMs: Long? = null,
        val coldStart: Boolean = false,
        val fineLocation: Boolean = false,
    )

    // ------------------------------------------------------- state snapshot

    /**
     * Refreshes [stateSnapshot] from the platform polls. Recorder loop thread
     * ONLY (listener callbacks and [beat]): every poll is its own isolated try,
     * one failing poll never stops the rest (spec B.6/B.7 best effort). The
     * receive path never calls this - it attaches the cached copy.
     */
    private fun refreshSnapshot() {
        val p = platform ?: return
        val snap = StateSnapshot(
            roleHeld = poll { p.roleHeldSms() },
            defaultSmsPackage = poll { p.defaultSmsPackage() },
            defaultSmsSub = poll { p.defaultSmsSubId() } ?: -1,
            activeDataSub = poll { p.activeDataSubId() } ?: -1,
            activeSubs = poll { p.activeSubs() } ?: emptyList(),
            servicePoll = poll { p.serviceStateSnapshot() },
            regInfosPoll = poll { p.regInfoSnapshot() } ?: emptyList(),
            imsUpPoll = poll { p.imsNetworkUp() } ?: false,
            dozeDeep = poll { p.dozeDeep() } ?: false,
            dozeLight = poll { p.dozeLight() } ?: false,
            batterySaver = poll { p.batterySaver() } ?: false,
            standbyBucket = poll { p.standbyBucket() } ?: -1,
            backgroundRestricted = poll { p.backgroundRestricted() } ?: false,
            exemptBatteryOpt = poll { p.ignoringBatteryOptimizations() } ?: false,
            procImportance = poll { p.processImportance() } ?: -1,
            airplane = poll { p.airplaneMode() } ?: false,
            raw = poll { p.queryRawTable() } ?: FlightRawSnapshot(null, null, "poll failed"),
            fineLocation = poll { p.fineLocationGranted() } ?: false,
            procStartMonoMs = procStartMonoFrom(p),
            coldStart = coldStartFrom(p),
        )
        stateSnapshot = snap
    }

    /** Process-start mono in the elapsedRealtime timebase (spec B.5 row 1), API 35+ only. */
    private fun procStartMonoFrom(p: FlightPlatform): Long? {
        if (android.os.Build.VERSION.SDK_INT < 35) return null
        val infos = poll { p.startInfos() } ?: return null
        val mine = infos.firstOrNull() ?: return null
        val ts = mine.timestamps
        val forkNs = ts[android.app.ApplicationStartInfo.START_TIMESTAMP_FORK]
            ?: ts[android.app.ApplicationStartInfo.START_TIMESTAMP_LAUNCH]
        if (forkNs == null || forkNs <= 0L) return null
        val forkUptimeMs = forkNs / 1_000_000L
        val sleepMs = android.os.SystemClock.elapsedRealtime() - android.os.SystemClock.uptimeMillis()
        return forkUptimeMs + sleepMs
    }

    /** Cold start or not: newest process-start reason is the SMS broadcast (API 35+ only). */
    private fun coldStartFrom(p: FlightPlatform): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 35) return false
        val infos = poll { p.startInfos() } ?: return false
        val first = infos.firstOrNull() ?: return false
        return first.reason == android.app.ApplicationStartInfo.START_REASON_BROADCAST
    }

    private fun <T> poll(block: () -> T): T? = runCatching { block() }.getOrNull()

    /** Posts one snapshot refresh onto the recorder loop; never blocks the caller (spec B.6). */
    private fun pokeSnapshotRefresh() {
        val l = loop ?: return
        l.post { refreshSnapshot() }
    }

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
        if (isRx || isStateTrigger(e)) pokeSnapshotRefresh()
        if (isRx && e.code != SmsRxCode.DELIVER_INTENT) buildStateRecord("sms-rx")
        else if (isStateTrigger(e)) buildStateRecord("event")
        w.offer(e.copy(seq = 0L))
        if (isRx && e.code == SmsRxCode.DELIVER_INTENT) buildStateRecord("sms-deliver")
        afterRecorded(e)
    }

    /** Boot id consistent across every record: BOOT_COUNT first, derived id only as fallback (spec B.2). */
    fun currentBootId(): Long {
        val cached = bootIdCached
        if (cached != null) return cached
        val p = platform ?: testPlatform
        if (p != null) {
            val b = p.bootId()
            bootIdCached = b
            return b
        }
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

    // ------------------------------------------------- cheap snapshot accessors

    /** Cached process importance; no binder poll on the caller (spec B.6). */
    fun snapshotProcImportance(): Int = stateSnapshot?.procImportance ?: -1

    /** Cached process-start mono (API 35+); null below or before the first refresh. */
    fun snapshotProcStartMonoMs(): Long? = stateSnapshot?.procStartMonoMs

    /** Cached cold-start flag (API 35+). */
    fun snapshotColdStart(): Boolean = stateSnapshot?.coldStart ?: false

    /** Cached Doze deep/light + battery saver. */
    fun snapshotDoze(): Map<String, Any?> {
        val s = stateSnapshot
        return mapOf(
            "deep" to (s?.dozeDeep ?: false),
            "light" to (s?.dozeLight ?: false),
            "power_save" to (s?.batterySaver ?: false),
        )
    }

    /** Cached role held; null when unavailable. */
    fun snapshotRoleHeld(): Boolean? = stateSnapshot?.roleHeld

    private fun recorded(pkg: FlightSmsPackage?): String? =
        if (pkg == null) FlightSmsStateReader.UNAVAILABLE else pkg.name

    // ------------------------------------------------------------- lifecycle

    /**
     * Mode switch for the app wiring. A recorder that cannot start (full disk, damaged
     * seq store) is a lost recording, never a lost process: an exception escaping here
     * would kill the app, and with it the receipt of texts, on every start.
     */
    fun setMode(on: Boolean, context: Context?) {
        try {
            if (on) start(context) else stop()
        } catch (e: Exception) {
            runCatching { android.util.Log.w("FlightRecorder", "RECORDER_MODE_FAILED on=$on error=${e.javaClass.simpleName}") }
            if (on) runCatching { stop() }
        }
    }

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
        bootIdCached = p.bootId()
        // One synchronous fill so the first records attach a complete snapshot; every
        // later refresh is async on the recorder loop (spec B.6 receive path never polls).
        refreshSnapshot()
        pokeSnapshotRefresh()
        recordProcessStart(p)
        recordExitHistory(p)
    }

    fun stop() {
        if (!recording) {
            // Partial start (spec B.6/B.8 leak): the writer construction threw after the
            // recorder loop was created, so stop() never ran the full path. Clean the loop
            // here - a HandlerThread left running with no cleanup path leaks a thread.
            val l = loop
            loop = null
            l?.quit()
            heartbeatCancellable?.cancel()
            heartbeatCancellable = null
            platform = null
            context = null
            return
        }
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
        context = null
        resetSessionState()
    }

    /** Per-session state: a mode off/on cycle starts clean (spec B.6/B.7). */
    private fun resetSessionState() {
        serviceSummary = null
        imsUp = null
        imsBlocked = false
        defaultNet = null
        defaultBlocked = false
        lastDefaultSmsSub = -2
        lastActiveDataSub = -2
        lastRoleHeld = null
        lastDefaultSmsPackage = null
        lastRegInfos = null
        lastRxMonoMs = null
        lastTxOkMonoMs = null
        lastBeatMonoMs = 0L
        // processStartRecorded is process-scoped, NOT reset on stop: a mode off/on cycle
        // inside one process must not record another recorder/PROCESS_START for a process
        // start that did not happen again (spec B.3 ties the record to process start).
        stateSnapshot = null
        bootIdCached = null
        synchronized(procPowerRing) { procPowerRing.clear() }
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
    ): Boolean {
        val p = platform ?: return false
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
        val w = writer ?: return false
        if (!recording) return false // a callback already in flight during stop() must not emit (spec B.6)
        if (isStateTrigger(e)) { pokeSnapshotRefresh(); buildStateRecord("event") } // inline before the offer: ordering is deterministic
        val accepted = w.offer(e)
        afterRecorded(e)
        return accepted
    }

    private fun afterRecorded(e: FlightEvent) {
        when {
            e.src == FlightSource.SMS_RX && e.code == SmsRxCode.DELIVER_INTENT -> {
                lastRxMonoMs = e.mono
            }
            e.src == FlightSource.SMS_TX && txOkCode(e.code) -> lastTxOkMonoMs = e.mono
        }
        if (e.src == FlightSource.PROC || e.src == FlightSource.POWER) {
            synchronized(procPowerRing) {
                procPowerRing.addLast(e)
                while (procPowerRing.size > PROC_POWER_KEPT) procPowerRing.removeFirst()
            }
        }
    }

    /**
     * One proc/power event in full (spec B.7 QUIET carries the last five, complete).
     * `seq` is the event's ON-DISK seq, read from the writer's id->seq map which is
     * filled at write time (spec B.2: seq is part of the event identity). Fallback,
     * documented: an event offered but not yet stamped when QUIET is built carries
     * its pre-writer seq (0) - the written record's seq is the writer's and wins.
     */
    private fun eventSummary(e: FlightEvent, writer: FlightWriter?): Map<String, Any?> = mapOf(
        "v" to e.v,
        "seq" to (writer?.seqWrittenFor(e.id) ?: e.seq),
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

    /**
     * `since_last_tx_ok_ms` counts successful sends only (spec B.7): a send that
     * failed or was refused must not update it. Slice 2 owns the send-path codes
     * ([SmsTxCode] is empty here); the success set stays empty until then, so no
     * SMS_TX event can satisfy it before its codes exist.
     */
    private fun txOkCode(code: FlightCode): Boolean = code in TX_OK_CODES

    private val TX_OK_CODES: Set<FlightCode> = emptySet()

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
                "cell" to cellOfRegInfos(regInfos, fineLocation = stateSnapshot?.fineLocation == true),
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
                            "cell" to cellOfRegInfos(listOf(it), fineLocation = stateSnapshot?.fineLocation == true),
                        )
                    },
                ),
            )
        }
    }

    // ------------------------------------------------------------- heartbeat

    internal fun beat() {
        if (!recording) return
        refreshSnapshot()
        rolePollAtHeartbeat()
        buildStateRecord("timer")
        val l = loop ?: return
        heartbeatCancellable = l.postDelayed({ beat() }, HEARTBEAT_MS)
    }

    /** isRoleHeld has no change listener without OBSERVE_ROLE_HOLDERS: poll at heartbeat (spec A.1 row 68). */
    private fun rolePollAtHeartbeat() {
        val p = platform ?: return
        val snap = stateSnapshot ?: return
        val held = snap.roleHeld
        // Unavailable is not a role change: no ROLE_LOST without an actual answer.
        if (held != null && held != lastRoleHeld) {
            lastRoleHeld = held
            emit(
                src = FlightSource.ROLE,
                code = if (held) RoleCode.ROLE_HELD else RoleCode.ROLE_LOST,
                f = mapOf("role_held" to held),
            )
        }
        val pkg = snap.defaultSmsPackage
        if (pkg != null && pkg != lastDefaultSmsPackage) {
            lastDefaultSmsPackage = pkg
            emit(
                src = FlightSource.ROLE,
                code = RoleCode.DEFAULT_SMS_PACKAGE_CHANGED,
                f = mapOf("package" to pkg.name, "is_self" to (pkg.name == p.packageName)),
            )
        }
    }

    private fun buildStateRecord(trigger: String) {
        val p = platform ?: return
        val w = writer ?: return
        val snap = stateSnapshot ?: StateSnapshot()
        val nowMono = p.nowMonoMs()
        val gapMs = nowMono - lastBeatMonoMs
        lastBeatMonoMs = nowMono
        val service = serviceSummary ?: snap.servicePoll
        val ps = service ?: FlightServiceSummary()
        val raw = snap.raw
        val drops = w.droppedCount()
        val sinceRx = lastRxMonoMs?.let { nowMono - it }
        val sinceTxOk = lastTxOkMonoMs?.let { nowMono - it }
        val ims = imsUp ?: snap.imsUpPoll
        val quiet = quietConditionHolds(snap, service, sinceRx, ims)
        val code = if (quiet) HeartbeatCode.QUIET else HeartbeatCode.BEAT
        val f = mutableMapOf<String, Any?>(
            "trigger" to trigger,
            "gap_ms" to gapMs,
            "voice_registered" to ps.voiceRegistered,
            "data_registered" to ps.dataRegistered,
            "rat" to ps.rat,
            "sms_service" to ps.smsAvailable,
            "ims_up" to ims,
            "role_held" to (snap.roleHeld ?: FlightSmsStateReader.UNAVAILABLE),
            "default_sms_sub" to snap.defaultSmsSub,
            "default_sms_package" to recorded(snap.defaultSmsPackage),
            "doze_deep" to snap.dozeDeep,
            "doze_light" to snap.dozeLight,
            "battery_saver" to snap.batterySaver,
            "standby_bucket" to snap.standbyBucket,
            "background_restricted" to snap.backgroundRestricted,
            "exempt_battery_opt" to snap.exemptBatteryOpt,
            "proc_importance" to snap.procImportance,
            "raw_rows" to raw.rows,
            "raw_oldest_age_ms" to raw.oldestAgeMs,
            "raw_error" to raw.error,
            "since_last_rx_ms" to sinceRx,
            "since_last_tx_ok_ms" to sinceTxOk,
            "drops" to drops,
            "cell" to cellOf(snap),
        )
        if (quiet) {
            synchronized(procPowerRing) {
                f["proc_power_last"] = procPowerRing.map { eventSummary(it, w) }
            }
        }
        emit(src = FlightSource.HEARTBEAT, code = code, f = f)
    }

    /** `cell` from the cached ServiceState cell identity: null unless fine location is granted (spec B.6). */
    private fun cellOf(snap: StateSnapshot): Map<String, Any?>? {
        if (!snap.fineLocation) return null
        return cellOfRegInfos(lastRegInfos ?: snap.regInfosPoll, fineLocation = true)
    }

    /** Cell identity of the PS registration; null when fine location is not granted (spec B.6). */
    private fun cellOfRegInfos(infos: List<FlightRegInfo>, fineLocation: Boolean): Map<String, Any?>? {
        if (!fineLocation) return null
        val ps = infos.firstOrNull { it.domain == android.telephony.NetworkRegistrationInfo.DOMAIN_PS } ?: return null
        val ci = ps.cellIdentity ?: return null
        return mapOf(
            "type" to ci.type,
            "mcc" to ci.mcc,
            "mnc" to ci.mnc,
            "pci" to ci.pci,
            "tac" to ci.tac,
            "id" to ci.id,
        )
    }

    /**
     * QUIET when ALL hold (spec B.7): in service on PS, IMS network up, role held,
     * not in airplane mode, no DELIVER_INTENT for N minutes (N from the debug
     * screen, default [DEFAULT_QUIET_MINUTES]). Every condition reads the cached
     * snapshot or the cheap callback fields - no poll on this thread.
     */
    private fun quietConditionHolds(
        snap: StateSnapshot,
        service: FlightServiceSummary?,
        sinceRxMs: Long?,
        ims: Boolean?,
    ): Boolean {
        if (sinceRxMs == null) return false
        if (sinceRxMs < DEFAULT_QUIET_MINUTES * 60_000L) return false
        val psRegistered = service?.dataRegistered == true
        if (!psRegistered) return false
        if (ims != true) return false
        if (snap.roleHeld != true) return false
        if (snap.airplane) return false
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
        // oldest first: chronological proc/EXIT records; every offer's acceptance is
        // tracked - a queue-full drop must never mark an exit seen-unwritten (spec B.3)
        var accepted = 0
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
            if (emit(src = FlightSource.PROC, code = ProcCode.EXIT, f = f)) accepted++
        }
        // Persist maxSeen only after the proc/EXIT records are durably on disk: flush()
        // offers an async marker, not a barrier, so a full queue or a kill before drain
        // could lose proc/EXIT records while maxSeen already advanced (spec B.3 one
        // proc/EXIT per new exit since the last seen timestamp, re-emitted until
        // seen-written). flushAwait() is the wait-only barrier: the writer loop itself
        // flushes+fsyncs before releasing its latch, the caller never flushes; and maxSeen
        // advances only for records actually offered accepted - any dropped offer in
        // this batch, or a barrier that could not drain, leaves maxSeen at lastSeen so
        // the exits are re-emitted on the next start instead of marked seen-unwritten
        // (fail-safe: never advance past a record that was not written).
        val drained = if (news.isEmpty()) true else writer?.flushAwait() == true
        val safeMax = if (news.isNotEmpty() && accepted == news.size && drained) maxSeen else lastSeen
        // Persist only after the barrier: a barrier that could not drain leaves maxSeen at
        // lastSeen and the exits re-emitted on the next start (fail-safe), so the write
        // itself must not happen before the barrier returned (spec B.3 seen-written).
        if (drained) runCatching { stateFile.writeText(safeMax.toString()) }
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
