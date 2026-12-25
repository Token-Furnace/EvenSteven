package org.evensteven.phone.network

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.evensteven.phone.BuildConfig
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.SipAccountRepository
import org.evensteven.phone.sip.SipTrustStore
import org.evensteven.phone.sip.SocksTurnRelayPolicy
import org.evensteven.feature.TailnetBridge
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class EmbeddedTailscaleState {
    STOPPED,
    STARTING,
    NEEDS_LOGIN,
    RUNNING,
    ERROR
}

@Immutable
data class EmbeddedTailscaleStatus(
    val state: EmbeddedTailscaleState = EmbeddedTailscaleState.STOPPED,
    val tailscaleIp: String = "",
    val loginUrl: String = "",
    val detail: String = "",
    /** True only when a restored node sign-in is pending and the node now NEEDS_LOGIN (issue #783). */
    val restoredSignInInvalid: Boolean = false
) {
    val isRunning: Boolean
        get() = state == EmbeddedTailscaleState.RUNNING
}

/**
 * Passes each relay-ready event to [onReady] once, through [post].
 *
 * Kept outside the manager on purpose (#1256): written inline, `onRelayReady(key)`
 * meant the listener's own method, so one event posted itself to the main
 * thread for ever and kept a processor core busy.
 */
internal fun relayReadyListener(
    post: (() -> Unit) -> Unit,
    onReady: (String) -> Unit,
): TailnetBridge.RelayReadyListener = object : TailnetBridge.RelayReadyListener {
    override fun onRelayReady(key: String) {
        post { onReady(key) }
    }
}

/**
 * Passes each wrong-certificate-date event to [onFailure] once, through [post],
 * discarding stale completions via [stale].
 *
 * Kept outside the manager on purpose (#1274, same mistake as #1256): written
 * inline, `onRelaySetupDateFailure(key, code)` meant the listener's own method,
 * so one event posted itself to the main thread for ever and the app was never
 * told. One event must lead to exactly one delivery, empty queue afterwards.
 */
internal fun relayDateFailureListener(
    post: (() -> Unit) -> Unit,
    onFailure: (String, Int) -> Unit,
    stale: (String) -> Boolean,
): TailnetBridge.RelayDateFailureListener = object : TailnetBridge.RelayDateFailureListener {
    override fun onRelaySetupDateFailure(key: String, code: Int) {
        if (stale(key)) return
        post { onFailure(key, code) }
    }
}

/**
 * Manages the embedded userspace Tailscale node (tsnet via gomobile) inside EvenSteven.
 * Does NOT use Android's VpnService slot, allowing users to run another VPN app simultaneously.
 */
class EmbeddedTailscaleManager(
    context: Context,
    private val settingsRepository: SettingsRepository,
    private val sipAccountRepository: SipAccountRepository,
    private val logSink: (String) -> Unit,
    private val onRunningChanged: (Boolean) -> Unit,
    private val onNetworkRecovered: () -> Unit = {},
    private val onSocksTurnRebound: (String) -> Unit = {},
    private val onSocksTurnMediaFailed: (String, String) -> Unit = { _, _ -> },
    // #1209: async relay-setup certificate-date verdict (bridge test connection
    // runs off-thread); default no-op keeps absent-bridge builds compiling.
    private val onRelaySetupDateFailure: (String, Int) -> Unit = { _, _ -> },
    // #1209 first-dial follow-up: remote-leg ready diagnostics only; the bridge
    // queues the first connection on readiness itself, so no auto re-register
    // here (double-REGISTER guard).
    private val onRelayReady: (String) -> Unit = {},
    // Null factory or bridgePresent == false means the gomobile bridge is
    // absent (feature split not delivered, or an AAR-less #23 build where
    // EvenStevenApp discovers no provider); only
    // TailscaleDeliveryGate.Decision.START (or explicit SOCKS/SOCKS+TURN
    // plugin relays) may invoke it. Default null: main never names the
    // gomobile adapter class, which lives in the withTailscale source set.
    bridgeFactory: (() -> TailnetBridge)? = null,
    bridgePresent: Boolean = bridgeFactory != null
) {
    private val appContext = context.applicationContext
    // Single-threaded dispatcher serializes start/stop/logout/restart calls cleanly with zero races
    private val lifecycleDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "EvenSteven-tsnet").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + lifecycleDispatcher)
    private val bridgeFactory: (() -> TailnetBridge)? = bridgeFactory
    // Internal (not private) so the switch-on lab relay extension in
    // src/remoteControlOn can read the same bridge-delivered/status state
    // the removed relay methods used; switch-off code has no relay entry.
    internal val bridgeDelivered: Boolean = bridgePresent && bridgeFactory != null
    internal val nativeBridge: TailnetBridge by lazy {
        // Defense in depth: the gate guarantees START before this lazy runs.
        val factory = bridgeFactory
        check(bridgeDelivered && factory != null) { UNAVAILABLE_DETAIL }
        factory!!()
    }
    private val bridge = EmbeddedBridgeLifecycle { settingsRepository.current.embeddedTailscaleEnabled }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateDir: File = File(appContext.filesDir, "tsnet-state")
    private val relayPorts = ConcurrentHashMap<String, Int>()
    // #1209: epoch guarding async relay-setup test completions. Bumped on
    // stop/start/state-loss; per-key last-seen epoch lets a completion that
    // raced a relay change discard itself as stale.
    @Volatile
    private var relayTestEpoch = 0
    private val relayEnsureEpoch = ConcurrentHashMap<String, Int>()
    private val dateFailureListenerInstalled = AtomicBoolean(false)
    private val readyListenerInstalled = AtomicBoolean(false)
    private val socksTurnController = SocksTurnRelayController(
        bridgeDelivered = bridgeDelivered,
        bridgeProvider = { nativeBridge },
        caCertPathProvider = {
            // Same root list as the tailnet relay (#499): system store +
            // bundled Mozilla roots + supplement, + lab CA in debug.
            SipTrustStore.ensure(appContext, includeLabCa = BuildConfig.DEBUG)
        },
        ensureNetworkMonitor = ::ensureNetworkMonitor,
        mainPoster = { runnable -> mainHandler.post(runnable) },
        onSocksTurnRebound = onSocksTurnRebound,
        onSocksTurnMediaFailed = onSocksTurnMediaFailed,
        rebindExecutor = { action -> scope.launch { action() } },
    )

    internal val _status = MutableStateFlow(EmbeddedTailscaleStatus())
    val status: StateFlow<EmbeddedTailscaleStatus> = _status.asStateFlow()

    @Volatile
    private var lastRunning = false
    /** E3: a switch verdict was missed (network available while not RUNNING, or
     * the +1500ms fire-time check failed transiently); post the deferred
     * onNetworkRecovered once on the next RUNNING transition. */
    @Volatile private var pendingNetworkRecovered = false

    @Volatile
    private var netCallbackRegistered = false

    @Volatile
    private var reconnectAttempt = 0

    private var reconnectJob: Job? = null
    private var transientDropJob: Job? = null
    private var networkRefreshJob: Job? = null

    private val defaultNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            pushInterfacesSnapshot()
            // SOCKS+TURN rebind runs independently of embeddedTailscaleEnabled so
            // Wi-Fi <-> LTE transitions rebind TURN and trigger re-INVITE even when
            // embedded Tailscale is OFF.
            socksTurnController.onNetworkAvailable(network)
            scope.launch {
                val enabled = settingsRepository.current.embeddedTailscaleEnabled
                if (!enabled) return@launch
                val cur = _status.value.state
                if (cur == EmbeddedTailscaleState.ERROR || cur == EmbeddedTailscaleState.STOPPED) {
                    reconnectAttempt = 0
                    reconnectJob?.cancel()
                    mainHandler.post { logSink("[tsnet] network available — triggering reconnect") }
                    startInternal()
                } else if (cur == EmbeddedTailscaleState.RUNNING) {
                    // Let tsnet rebind DERP/WireGuard after NetMon.InjectEvent(), then refresh SIP REGISTER
                    networkRefreshJob?.cancel()
                    networkRefreshJob = scope.launch {
                        delay(1500L)
                        if (_status.value.state == EmbeddedTailscaleState.RUNNING) {
                            mainHandler.post { onNetworkRecovered() }
                        } else if (lastRunning) {
                            // E3: transient STARTING at fire time dropped the verdict for this
                            // switch; remember it so the next RUNNING transition posts it once.
                            pendingNetworkRecovered = true
                        }
                    }
                } else if (lastRunning) {
                    // E3: network available while tsnet left RUNNING (STARTING re-handshake
                    // mid-switch); no refresh job is scheduled, but the switch verdict must
                    // not be lost — remember it for the next RUNNING transition.
                    pendingNetworkRecovered = true
                }
            }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            pushInterfacesSnapshot()
            val addrs = linkProperties.linkAddresses
                .mapNotNull { it.address?.hostAddress?.substringBefore('%') }
                .toSet()
            socksTurnController.onLinkPropertiesChanged(network, addrs)
        }

        override fun onLost(network: Network) {
            pushInterfacesSnapshot()
            socksTurnController.onNetworkLost(network)
        }
    }

    private val bridgeCallback = object : TailnetBridge.Listener {
        override fun onStateChanged(state: String?, ip: String?, loginURL: String?, detail: String?) {
            val mapped = when (state.orEmpty().uppercase()) {
                "STARTING" -> EmbeddedTailscaleState.STARTING
                "NEEDS_LOGIN" -> EmbeddedTailscaleState.NEEDS_LOGIN
                "RUNNING" -> EmbeddedTailscaleState.RUNNING
                "ERROR" -> EmbeddedTailscaleState.ERROR
                else -> EmbeddedTailscaleState.STOPPED
            }
            val next = EmbeddedTailscaleStatus(
                state = mapped,
                tailscaleIp = ip.orEmpty(),
                loginUrl = loginURL.orEmpty(),
                detail = detail.orEmpty(),
                restoredSignInInvalid = mapped == EmbeddedTailscaleState.NEEDS_LOGIN &&
                    settingsRepository.embeddedTsRestoredSignInPending
            )
            _status.value = next

            when (mapped) {
                EmbeddedTailscaleState.RUNNING -> {
                    // The (possibly restored) sign-in works: no longer pending.
                    if (settingsRepository.embeddedTsRestoredSignInPending) {
                        settingsRepository.embeddedTsRestoredSignInPending = false
                    }
                    reconnectAttempt = 0
                    reconnectJob?.cancel()
                    transientDropJob?.cancel()
                    if (!lastRunning) {
                        lastRunning = true
                        mainHandler.post { onRunningChanged(true) }
                    }
                    if (pendingNetworkRecovered) {
                        // E3: a switch verdict was missed while not RUNNING; post the
                        // deferred onNetworkRecovered once on this RUNNING transition.
                        pendingNetworkRecovered = false
                        mainHandler.post { onNetworkRecovered() }
                    }
                }

                EmbeddedTailscaleState.STARTING -> {
                    // Debounce brief RUNNING -> STARTING re-handshakes (e.g. Wi-Fi/LTE roam or Doze wake)
                    // so we don't tear down SIP accounts and flap during transient reconnects.
                    if (lastRunning) {
                        transientDropJob?.cancel()
                        transientDropJob = scope.launch {
                            delay(TRANSIENT_GRACE_MS)
                            if (_status.value.state != EmbeddedTailscaleState.RUNNING && lastRunning) {
                                relayPorts.clear()
                                bumpRelayTestEpoch()
                                lastRunning = false
                                mainHandler.post { onRunningChanged(false) }
                            }
                        }
                    }
                }

                EmbeddedTailscaleState.ERROR -> {
                    transientDropJob?.cancel()
                    relayPorts.clear()
                    bumpRelayTestEpoch()
                    if (lastRunning) {
                        lastRunning = false
                        mainHandler.post { onRunningChanged(false) }
                    }
                    scheduleReconnectIfEnabled()
                }

                EmbeddedTailscaleState.STOPPED,
                EmbeddedTailscaleState.NEEDS_LOGIN -> {
                    transientDropJob?.cancel()
                    relayPorts.clear()
                    bumpRelayTestEpoch()
                    if (lastRunning) {
                        lastRunning = false
                        mainHandler.post { onRunningChanged(false) }
                    }
                }
            }
        }

        override fun onLog(line: String?) {
            if (!line.isNullOrBlank()) {
                // Mirror to logcat as well as the UI panel: the coordinator
                // sip-log sink is memory-only (last 60, UI), so bridge
                // diagnostics (relay ready/failed, SDP rewrite skips,
                // #377) were invisible in device logcat captures. DEBUG-
                // gated like the rest of SIP diagnostics (stamped device
                // builds are debug; release logcat stays clean per
                // PRIVACY/DATA-FLOW diagnostics policy).
                if (BuildConfig.DEBUG) {
                    Log.i("EvenStevenSip", "[tsnet] $line")
                }
                mainHandler.post { logSink("[tsnet] $line") }
            }
        }
    }

    private fun scheduleReconnectIfEnabled() {
        if (!settingsRepository.current.embeddedTailscaleEnabled) return
        reconnectJob?.cancel()
        val attempt = reconnectAttempt++
        val delayMs = RECONNECT_BACKOFF_MS[attempt.coerceAtMost(RECONNECT_BACKOFF_MS.lastIndex)]
        mainHandler.post {
            logSink("[tsnet] scheduling auto-reconnect in ${delayMs / 1000}s (attempt ${attempt + 1})")
        }
        reconnectJob = scope.launch {
            delay(delayMs)
            if (settingsRepository.current.embeddedTailscaleEnabled &&
                _status.value.state != EmbeddedTailscaleState.RUNNING &&
                _status.value.state != EmbeddedTailscaleState.NEEDS_LOGIN
            ) {
                startInternal()
            }
        }
    }

    /**
     * While a restored sign-in is unproven, start without the stored auth key (#783): if the
     * server no longer knows the node, a spent key would leave it on "starting" forever and a
     * reusable one would silently join as a new device. Without a key it asks for a sign-in.
     */
    private fun authKeyForStart(): String =
        if (settingsRepository.embeddedTsRestoredSignInPending) "" else sipAccountRepository.getTailscaleAuthKey()

    private fun startInternal() {
        val cfg = settingsRepository.current
        if (!cfg.embeddedTailscaleEnabled) return
        val authKey = authKeyForStart()
        val hostname = cfg.embeddedTailscaleHostname.trim().ifBlank { "evensteven" }
        val controlUrl = cfg.embeddedTailscaleControlUrl.trim()
        startBlocking(hostname, authKey, controlUrl)
    }

    @Synchronized
    private fun ensureNetworkMonitor() {
        if (netCallbackRegistered) return
        runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return
            cm.registerDefaultNetworkCallback(defaultNetworkCallback)
            netCallbackRegistered = true
        }
    }

    /** Returns false when a started bridge could not be shut down. */
    private fun stopBridge(logout: Boolean = false): Boolean {
        synchronized(this) {
            if (netCallbackRegistered && !socksTurnController.shouldKeepNetworkMonitor(embeddedTailscaleEnabled = false)) {
                runCatching {
                    val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                    cm.unregisterNetworkCallback(defaultNetworkCallback)
                    netCallbackRegistered = false
                }
            }
        }
        // Absent bridge: nothing was ever started, so there is nothing to
        // shut down — return gracefully instead of touching the lazy bridge
        // (whose check() would throw and surface as a spurious shutdown failure).
        if (!bridgeDelivered) return true
        return runCatching {
            bridge.shutdown {
                if (logout) nativeBridge.logout() else nativeBridge.stop()
            }
        }.onFailure { mainHandler.post { logSink("[tsnet] shutdown failed") } }.isSuccess
    }

    private fun pushInterfacesSnapshot() {
        if (!bridge.isActive) return
        val json = collectAndroidInterfacesJson()
        runCatching { nativeBridge.updateInterfaces(json) }
    }

    private fun collectAndroidInterfacesJson(): String {
        val arr = JSONArray()
        val seenNames = HashSet<String>()
        var nextIndex = 1
        runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching
            val activeNet = cm.activeNetwork
            val networks = buildList {
                if (activeNet != null) add(activeNet)
                @Suppress("DEPRECATION")
                cm.allNetworks.forEach { n -> if (n != activeNet) add(n) }
            }
            for (network in networks) {
                val lp = cm.getLinkProperties(network) ?: continue
                val ifName = lp.interfaceName?.trim().orEmpty()
                if (ifName.isEmpty() || !seenNames.add(ifName)) continue
                val addrsArr = JSONArray()
                lp.linkAddresses.forEach { la ->
                    val hostAddr = la.address?.hostAddress?.substringBefore('%') ?: return@forEach
                    addrsArr.put("$hostAddr/${la.prefixLength}")
                }
                // minSdk 33 (#851): LinkProperties.mtu is API 29+, so only the
                // "unset" (0) case still needs the 1500 default.
                val mtu = if (lp.mtu > 0) lp.mtu else 1500
                arr.put(
                    JSONObject().apply {
                        put("name", ifName)
                        put("index", nextIndex++)
                        put("mtu", mtu)
                        put("up", true)
                        put("loopback", ifName == "lo")
                        put("isDefault", network == activeNet)
                        put("addrs", addrsArr)
                    }
                )
            }
        }
        return arr.toString()
    }

    /**
     * Single control path for the embedded tailnet (#13 consolidation):
     * persist the enabled preference first (every start gate re-reads it),
     * then start. Callers must not set the preference separately.
     */
    fun enable() {
        settingsRepository.setEmbeddedTailscaleEnabled(true)
        start()
    }

    /** Persist disabled, then stop. Mirrors the former toggle-off path. */
    fun disable() {
        settingsRepository.setEmbeddedTailscaleEnabled(false)
        stop()
    }

    /** Persist disabled, then log out (former logout call-site order). */
    fun disableAndLogout() {
        settingsRepository.setEmbeddedTailscaleEnabled(false)
        logout()
    }

    fun startIfEnabled() {
        when (TailscaleDeliveryGate.decide(
            bridgePresent = bridgeDelivered,
            enabled = settingsRepository.current.embeddedTailscaleEnabled,
            alreadyRunning = bridge.isActive
        )) {
            TailscaleDeliveryGate.Decision.START -> start()
            TailscaleDeliveryGate.Decision.SKIP_DISABLED -> Unit
            TailscaleDeliveryGate.Decision.SKIP_RUNNING -> Unit
            TailscaleDeliveryGate.Decision.UNAVAILABLE -> reportBridgeUnavailable()
        }
    }

    fun start() {
        when (TailscaleDeliveryGate.decide(
            bridgePresent = bridgeDelivered,
            enabled = settingsRepository.current.embeddedTailscaleEnabled,
            alreadyRunning = bridge.isActive
        )) {
            TailscaleDeliveryGate.Decision.START -> Unit
            TailscaleDeliveryGate.Decision.SKIP_DISABLED,
            TailscaleDeliveryGate.Decision.SKIP_RUNNING -> return
            TailscaleDeliveryGate.Decision.UNAVAILABLE -> {
                reportBridgeUnavailable()
                return
            }
        }
        val cfg = settingsRepository.current
        val authKey = authKeyForStart()
        val hostname = cfg.embeddedTailscaleHostname.trim().ifBlank { "evensteven" }
        val controlUrl = cfg.embeddedTailscaleControlUrl.trim()

        scope.launch {
            startBlocking(hostname, authKey, controlUrl)
        }
    }

    private fun reportBridgeUnavailable() {
        _status.value = _status.value.copy(detail = UNAVAILABLE_DETAIL)
        mainHandler.post { logSink("[tsnet] $UNAVAILABLE_DETAIL") }
    }

    private fun startBlocking(hostname: String, authKey: String, controlUrl: String) {
        // startBlocking is only entered by start/restart/reconnect after election
        // to start; revalidate delivery and enablement before touching the bridge.
        when (TailscaleDeliveryGate.decide(
            bridgePresent = bridgeDelivered,
            enabled = settingsRepository.current.embeddedTailscaleEnabled,
            alreadyRunning = false
        )) {
            TailscaleDeliveryGate.Decision.START -> Unit
            TailscaleDeliveryGate.Decision.UNAVAILABLE -> {
                reportBridgeUnavailable()
                return
            }
            TailscaleDeliveryGate.Decision.SKIP_DISABLED,
            TailscaleDeliveryGate.Decision.SKIP_RUNNING -> return
        }
        runCatching {
            bridge.start {
                if (!stateDir.exists()) stateDir.mkdirs()
                ensureNetworkMonitor()
                pushInterfacesSnapshot()
                nativeBridge.start(
                    stateDir.absolutePath,
                    hostname,
                    authKey,
                    controlUrl,
                    bridgeCallback
                )
            }
        }.onFailure { err ->
            val msg = err.message ?: err.javaClass.simpleName
            _status.value = EmbeddedTailscaleStatus(
                state = EmbeddedTailscaleState.ERROR,
                detail = msg
            )
            mainHandler.post { logSink("[tsnet] failed to start: $msg") }
        }
    }

    fun stop() {
        reconnectJob?.cancel()
        transientDropJob?.cancel()
        networkRefreshJob?.cancel()
        reconnectAttempt = 0
        relayPorts.clear()
        bumpRelayTestEpoch()
        scope.launch {
            stopBridge()
        }
    }

    fun logout() {
        if (settingsRepository.embeddedTsRestoredSignInPending) {
            settingsRepository.embeddedTsRestoredSignInPending = false
        }
        reconnectJob?.cancel()
        transientDropJob?.cancel()
        networkRefreshJob?.cancel()
        reconnectAttempt = 0
        relayPorts.clear()
        bumpRelayTestEpoch()
        scope.launch {
            stopBridge(logout = true)
            runCatching { stateDir.deleteRecursively() }
        }
    }

    private val nodeStateFile: File get() = File(stateDir, TailscaleNodeState.FILE_NAME)

    /**
     * The node state for a passphrase-protected backup, or null when this install is not signed
     * in. Throws when the node is connected but its state cannot be read: a backup must not
     * quietly lack the sign-in. Never logs content.
     */
    suspend fun readNodeStateForBackup(): ByteArray? = withContext(lifecycleDispatcher) {
        val bytes = runCatching { nodeStateFile.takeIf { it.isFile }?.readBytes() }.getOrNull()
        if (bytes != null && TailscaleNodeState.isSignedInState(bytes)) return@withContext bytes
        bytes?.fill(0)
        check(!_status.value.isRunning) { "node state unreadable" }
        null
    }

    /**
     * Restores a saved node state together with the settings written by [applySettings], see
     * [NodeStateReplacement] for the order and the failure rules. The caller wipes [bytes].
     */
    suspend fun <T> replaceNodeState(bytes: ByteArray, applySettings: () -> T): T =
        withContext(lifecycleDispatcher + NonCancellable) {
            reconnectJob?.cancel()
            transientDropJob?.cancel()
            networkRefreshJob?.cancel()
            reconnectAttempt = 0
            relayPorts.clear()
            bumpRelayTestEpoch()
            NodeStateReplacement.run(
                file = nodeStateFile,
                bytes = bytes,
                stop = { stopBridge() },
                applySettings = applySettings,
                onApplied = { settingsRepository.embeddedTsRestoredSignInPending = true },
                start = { startInternal() },
            )
        }

    fun restartIfEnabled() {
        val cfg = settingsRepository.current
        val enabled = cfg.embeddedTailscaleEnabled
        val authKey = authKeyForStart()
        val hostname = cfg.embeddedTailscaleHostname.trim().ifBlank { "evensteven" }
        val controlUrl = cfg.embeddedTailscaleControlUrl.trim()

        reconnectJob?.cancel()
        transientDropJob?.cancel()
        networkRefreshJob?.cancel()
        reconnectAttempt = 0
        relayPorts.clear()
        bumpRelayTestEpoch()
        scope.launch {
            stopBridge()
            if (enabled) {
                startBlocking(hostname, authKey, controlUrl)
            }
        }
    }

    /**
     * Issue #366 blank loginUrl recovery: the node reports NEEDS_LOGIN without a
     * usable sign-in address, so the guided Sign in has no browser URL to open and
     * nothing re-asks by itself ([scheduleReconnectIfEnabled] skips NEEDS_LOGIN).
     * Re-start the embedded node the way Configure's save does: startup re-asks
     * control for a sign-in (the bridge's StartLoginInteractive) and the fresh
     * BrowseToURL arrives as the loginUrl the guided card shows.
     */
    fun askNewSignInAddress() {
        restartIfEnabled()
    }

    /**
     * Ensures a local loopback SIP+RTP relay on 127.0.0.1:<port> forwarding to remoteHost:remotePort
     * over the embedded Tailnet. Returns null if tsnet is not currently RUNNING.
     * Every call delegates to the bridge: its fast path reuses the existing
     * relay and re-probes it, so a certificate rotated expired on a live
     * reused relay surfaces fail-closed (#598 residual) instead of a
     * silently cached port.
     * On a remote certificate failure the bridge returns the
     * negative [SocksTurnRelayPolicy] setup codes (-2/-3 date, issue #598
     * parity with the SOCKS legs; -4 certificate not trusted, issue
     * #1116); those are passed through verbatim (never usable ports) so
     * the engine gate renders the dedicated refusal instead of the
     * generic offline detail.
     */
    fun ensureSipRelay(remoteHost: String, remotePort: Int, transport: String): Int? {
        if (!bridge.isActive) return null
        installRelayDateFailureListenerOnce()
        val st = _status.value.state
        if (st != EmbeddedTailscaleState.RUNNING && st != EmbeddedTailscaleState.STARTING) return null
        val host = remoteHost.trim()
        if (host.isEmpty()) return null
        val normalizedTransport = when {
            transport.equals("TCP", ignoreCase = true) -> "TCP"
            transport.equals("TLS", ignoreCase = true) -> "TLS"
            else -> "UDP"
        }
        val key = "${host.lowercase()}:$remotePort:$normalizedTransport"
        if (st != EmbeddedTailscaleState.RUNNING) return null
        relayEnsureEpoch[key] = relayTestEpoch

        // Same root list LinphoneEngine trusts (#499): system store + bundled
        // Mozilla roots + supplement, plus the lab CA in debug builds. The
        // bridge verifies the remote TLS leg against it (#377). Never insecure.
        val caCertPath = SipTrustStore.ensure(appContext, includeLabCa = BuildConfig.DEBUG)
        // Issue #625: classify date-skewed roots in the relay root pool before
        // the leg dials. Verification stays fully on (the bridge still fails
        // closed); this only names the clock-skew cause instead of a bare error.
        relayRootPoolDateCause(caCertPath)?.let { cause ->
            logSink("[tsnet] " + relayRootPoolDateSkewLogLine(cause))
        }
        val port = runCatching {
            nativeBridge.ensureSipRelay(host, remotePort.toLong(), normalizedTransport, caCertPath).toInt()
        }.getOrDefault(-1)

        if (port > 0) {
            relayPorts[key] = port
            return port
        }
        return when (port) {
            SocksTurnRelayPolicy.SETUP_TLS_CERT_EXPIRED,
            SocksTurnRelayPolicy.SETUP_TLS_CERT_NOT_YET_VALID,
            SocksTurnRelayPolicy.SETUP_TLS_CERT_UNTRUSTED,
            -> port
            else -> null
        }
    }

    /** #1209: stop/start or state loss invalidates in-flight test completions. */
    private fun bumpRelayTestEpoch() {
        relayTestEpoch++
        relayEnsureEpoch.clear()
    }

    /**
     * #1209: installs the async relay-setup certificate-date listener once.
     * The bridge's test connection runs off the main thread; a wrong-date
     * verdict arrives here when the test completes and must still surface as
     * the dedicated clock-skew refusal (#598 semantics) — unless stop/start
     * or a relay change raced the completion (epoch guard discards stale).
     */
    private fun installRelayDateFailureListenerOnce() {
        if (!bridgeDelivered) return
        if (!dateFailureListenerInstalled.compareAndSet(false, true)) return
        runCatching {
            nativeBridge.installRelayDateFailureListener(
                relayDateFailureListener(
                    post = { mainHandler.post(it) },
                    onFailure = onRelaySetupDateFailure,
                    stale = { key -> relayDateFailureStale(relayEnsureEpoch, relayTestEpoch, key) },
                )
            )
        }.onFailure {
            dateFailureListenerInstalled.set(false)
        }
        installRelayReadyListenerOnce()
    }

    /**
     * #1209 first-dial follow-up: remote-leg ready diagnostics listener, once.
     * Deliberately no auto re-register: the bridge already queues the first
     * loopback connection on readiness, and a wake here would double REGISTER
     * with the engine's own retry ladder.
     */
    private fun installRelayReadyListenerOnce() {
        if (!bridgeDelivered) return
        if (!readyListenerInstalled.compareAndSet(false, true)) return
        runCatching {
            nativeBridge.installRelayReadyListener(
                relayReadyListener({ mainHandler.post(it) }, onRelayReady)
            )
        }.onFailure {
            readyListenerInstalled.set(false)
        }
    }

    // The lab tailnet relay entry points live only in src/remoteControlOn
    // (LabTailscaleRelay extensions); switch-off builds have no relay
    // method here at all. See docs/REMOTE-CONTROL.md.

    /**
     * Ensures a loopback SIP relay via the SOCKS5 plugin leg (#52 Slice A):
     * independent of tsnet state. Returns null when the bridge feature is
     * absent or invalid — callers must refuse fail-closed, never direct.
     * The proxy password is never logged.
     */
    fun ensureSocksSipRelay(
        proxyHost: String,
        proxyPort: Int,
        proxyUser: String,
        proxyPass: String,
        proxyTls: Boolean = false,
        remoteHost: String,
        remotePort: Int,
    ): Int? = socksTurnController.ensureSocksSipRelay(
        proxyHost = proxyHost,
        proxyPort = proxyPort,
        proxyUser = proxyUser,
        proxyPass = proxyPass,
        proxyTls = proxyTls,
        remoteHost = remoteHost,
        remotePort = remotePort,
    )

    /**
     * Ensures a loopback SIP+TURN relay via the SOCKS5+TURN network plugin
     * (#52/#53), independent of embedded Tailscale (`tsnet`) state. Registers
     * the default network callback and relay event listener so Wi-Fi <-> LTE
     * transitions rebind TURN and fire [onSocksTurnRebound]/[onSocksTurnMediaFailed]
     * even when Tailnet is OFF. Returns null if the bridge feature is absent or
     * params are invalid (fail-closed). Passwords are never logged.
     */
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
    ): Int? = socksTurnController.ensureSocksTurnSipRelay(
        proxyHost = proxyHost,
        proxyPort = proxyPort,
        proxyUser = proxyUser,
        proxyPass = proxyPass,
        proxyTls = proxyTls,
        remoteHost = remoteHost,
        remotePort = remotePort,
        turnHost = turnHost,
        turnPort = turnPort,
        turnUser = turnUser,
        turnPass = turnPass,
        turnRealm = turnRealm,
        turnTransport = turnTransport,
    )

    fun rebindSocksTurnRelays() {
        socksTurnController.rebindSocksTurnRelays()
    }

    fun turnRelayStats(): String = socksTurnController.turnRelayStats()

    /**
     * Issue #491: relay auth token for a tailnet SIP relay; fetching it
     * arms the bridge first-frame gate. Null when the bridge feature is
     * absent or no such relay exists (gate then stays off — callers
     * proceed without a token param). Never log the returned value.
     */
    fun sipRelayToken(remoteHost: String, remotePort: Int, transport: String): String? {
        if (!bridgeDelivered) return null
        val host = remoteHost.trim()
        if (host.isEmpty() || remotePort !in 1..65535) return null
        val normalized = when {
            transport.equals("TCP", ignoreCase = true) -> "TCP"
            transport.equals("TLS", ignoreCase = true) -> "TLS"
            else -> "UDP"
        }
        return runCatching {
            nativeBridge.sipRelayToken(host, remotePort.toLong(), normalized)
        }.getOrDefault("").takeIf { it.isNotBlank() }
    }

    /** Issue #491: relay auth token for a SOCKS SIP relay. See [sipRelayToken]. */
    fun socksRelayToken(
        proxyHost: String, proxyPort: Int, proxyUser: String, proxyTls: Boolean,
        remoteHost: String, remotePort: Int,
    ): String? {
        if (!bridgeDelivered) return null
        val proxy = proxyHost.trim()
        val host = remoteHost.trim()
        if (proxy.isEmpty() || host.isEmpty()) return null
        if (proxyPort !in 1..65535 || remotePort !in 1..65535) return null
        return runCatching {
            nativeBridge.socksRelayToken(
                proxy, proxyPort.toLong(), proxyUser, proxyTls, host, remotePort.toLong(),
            )
        }.getOrDefault("").takeIf { it.isNotBlank() }
    }

    /** #1241 F: kept-connection check result for tunnel legs. Fail-closed on
     * any exception (bridge mid-teardown, JNI throw, AAR-less build): unknown
     * kept-leg state must take the refresh branch, never silently "healthy"
     * (fail-open would skip refreshSipRegistrations exactly when the verdict is
     * unknown; the repo's own convention is fail-closed, see ensureSipRelay). */
    fun keptLegsHealthy(): Boolean = runCatching { nativeBridge.keptLegsHealthy() }.getOrDefault(false)

    /** Issue #491: relay auth token for a SOCKS+TURN relay. See [sipRelayToken]. */
    fun socksTurnRelayToken(
        proxyHost: String, proxyPort: Int, proxyUser: String, proxyTls: Boolean,
        remoteHost: String, remotePort: Int,
        turnHost: String, turnPort: Int, turnTransport: String,
    ): String? {
        if (!bridgeDelivered) return null
        val proxy = proxyHost.trim()
        val host = remoteHost.trim()
        val turn = turnHost.trim()
        if (proxy.isEmpty() || host.isEmpty() || turn.isEmpty()) return null
        if (proxyPort !in 1..65535 || remotePort !in 1..65535 || turnPort !in 1..65535) return null
        return runCatching {
            nativeBridge.socksTurnRelayToken(
                proxy, proxyPort.toLong(), proxyUser, proxyTls, host, remotePort.toLong(),
                turn, turnPort.toLong(), turnTransport,
            )
        }.getOrDefault("").takeIf { it.isNotBlank() }
    }

    fun rebindRelays() {
        if (!settingsRepository.current.embeddedTailscaleEnabled) return
        scope.launch {
            if (!bridge.isActive) return@launch
            pushInterfacesSnapshot()
            runCatching { nativeBridge.rebindRelays() }
        }
    }

    fun openLoginUrl(context: Context): Boolean {
        val url = _status.value.loginUrl.trim()
        if (url.isEmpty()) return false
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    companion object {
        private const val TRANSIENT_GRACE_MS = 8_000L
        /** Static, category-only detail; never includes exception or user data. */
        internal const val UNAVAILABLE_DETAIL = "embedded-tailscale-unavailable"
        private val RECONNECT_BACKOFF_MS = longArrayOf(3_000L, 6_000L, 12_000L, 24_000L, 45_000L, 60_000L)
    }
}
