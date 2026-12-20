package org.evensteven.phone.push

import java.util.concurrent.atomic.AtomicInteger
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.SipAccountRepository
import org.evensteven.phone.service.SipForegroundService

/**
 * Coordinates UnifiedPush (external distributor) and Direct ntfy (self-hosted SSE) push wake-up
 * for reliable incoming SIP calls with zero Google Play Services / Firebase.
 */
class PushNotificationManager(
    context: Context,
    private val settingsRepository: SettingsRepository,
    private val sipAccountRepository: SipAccountRepository,
    private val logSink: (String) -> Unit,
    private val onEndpointChanged: () -> Unit,
    private val onWakeSip: () -> Unit
) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(PushRuntimeState())
    val state: StateFlow<PushRuntimeState> = _state.asStateFlow()

    private var directClient: DirectNtfyClient? = null
    private var activeSseSignature: String = ""
    // Invalidates pending wake-retry chains: a newer wake or stop() wins.
    // Atomic: handleIncomingPushWake runs on the direct-ntfy SSE worker
    // thread while stop()/scheduling run on main (ccpump defect 2 on #667).
    private val wakeRetryGeneration = AtomicInteger(0)

    fun startOrUpdate() {
        val cfg = settingsRepository.current
        if (!cfg.pushEnabled) {
            stopDirectClient()
            _state.value = PushRuntimeState(active = false, connected = false, endpointUrl = "", statusDetail = "")
            return
        }

        when (cfg.pushMode) {
            PushMode.UNIFIED_PUSH -> {
                stopDirectClient()
                val distributor = cfg.pushDistributorPackage.ifBlank {
                    UnifiedPushProtocol.discoverDistributors(appContext).firstOrNull()?.packageName.orEmpty()
                }
                if (distributor.isBlank()) {
                    _state.value = PushRuntimeState(
                        active = true,
                        connected = false,
                        endpointUrl = cfg.pushUnifiedEndpoint,
                        statusDetail = "No UnifiedPush distributor installed"
                    )
                    return
                }
                if (distributor != cfg.pushDistributorPackage) {
                    settingsRepository.setPushDistributorPackage(distributor)
                }
                val token = settingsRepository.getOrCreatePushToken()
                val existingEndpoint = cfg.pushUnifiedEndpoint
                _state.value = PushRuntimeState(
                    active = true,
                    connected = existingEndpoint.isNotBlank(),
                    endpointUrl = existingEndpoint,
                    statusDetail = if (existingEndpoint.isNotBlank()) "Ready ($distributor)" else "Registering with $distributor…",
                    lastWakeAtMs = _state.value.lastWakeAtMs
                )
                UnifiedPushProtocol.sendRegister(appContext, distributor, token)
            }

            PushMode.DIRECT_NTFY -> {
                val topic = cfg.pushNtfyTopic.ifBlank {
                    PushConfigHelper.generateRandomTopic().also { settingsRepository.setPushNtfyTopic(it) }
                }
                val endpoint = PushConfigHelper.buildDirectNtfyEndpoint(cfg.pushNtfyServerUrl, topic)
                val sseUrl = PushConfigHelper.buildDirectNtfySseUrl(cfg.pushNtfyServerUrl, topic)
                if (endpoint.isEmpty() || sseUrl.isEmpty()) {
                    stopDirectClient()
                    _state.value = PushRuntimeState(
                        active = true,
                        connected = false,
                        endpointUrl = "",
                        statusDetail = "Invalid ntfy server URL"
                    )
                    return
                }
                val authToken = sipAccountRepository.getNtfyAuthToken()
                val sig = "$sseUrl|${authToken.hashCode()}"
                if (directClient != null && activeSseSignature == sig) {
                    return
                }
                stopDirectClient()
                activeSseSignature = sig
                _state.value = PushRuntimeState(
                    active = true,
                    connected = false,
                    endpointUrl = endpoint,
                    statusDetail = "Connecting…",
                    lastWakeAtMs = _state.value.lastWakeAtMs
                )
                directClient = DirectNtfyClient(
                    sseUrl = sseUrl,
                    authToken = authToken,
                    onStateChanged = { connected, detail ->
                        mainHandler.post {
                            if (!settingsRepository.current.pushEnabled ||
                                settingsRepository.current.pushMode != PushMode.DIRECT_NTFY
                            ) return@post
                            _state.value = _state.value.copy(
                                active = true,
                                connected = connected,
                                endpointUrl = endpoint,
                                statusDetail = detail
                            )
                        }
                    },
                    onWake = ::handleIncomingPushWake,
                    logSink = { line ->
                        mainHandler.post { logSink(line) }
                    }
                ).also { it.start() }
            }
        }
    }

    fun reregisterUnifiedPush() {
        val cfg = settingsRepository.current
        if (!cfg.pushEnabled || cfg.pushMode != PushMode.UNIFIED_PUSH) return
        val dist = cfg.pushDistributorPackage.ifBlank {
            UnifiedPushProtocol.discoverDistributors(appContext).firstOrNull()?.packageName.orEmpty()
        }
        if (dist.isBlank()) {
            startOrUpdate()
            return
        }
        val token = settingsRepository.getOrCreatePushToken()
        UnifiedPushProtocol.sendRegister(appContext, dist, token)
        logSink("UnifiedPush: requested registration")
    }

    fun unregisterUnifiedPushIfNeeded(previousDistributor: String) {
        if (previousDistributor.isBlank()) return
        val token = settingsRepository.getOrCreatePushToken()
        UnifiedPushProtocol.sendUnregister(appContext, previousDistributor, token)
    }

    fun stop() {
        wakeRetryGeneration.incrementAndGet()
        stopDirectClient()
        _state.value = _state.value.copy(active = false, connected = false)
    }

    /**
     * Terminal in-service startForeground failure reported by
     * SipForegroundService after its own retries are exhausted.
     *
     * The dispatch itself had succeeded, so no push retry chain exists; only
     * the recorded outcome still claimed success. This does not schedule a
     * retry - the service owns that ladder.
     */
    fun onSipForegroundStartFailed() {
        // Terminal failure supersedes any in-flight push retry chain.
        wakeRetryGeneration.incrementAndGet()
        _state.value = PushWakeRetry.terminalFailureState(_state.value)
        logSink("Push wake: SIP foreground service failed to start")
    }

    fun onNetworkAvailable() {
        val cfg = settingsRepository.current
        if (!cfg.pushEnabled || cfg.pushMode != PushMode.DIRECT_NTFY) return
        if (directClient != null && !_state.value.connected) {
            directClient?.reconnectNow()
        } else if (directClient == null) {
            startOrUpdate()
        }
    }

    fun onUnifiedPushNewEndpoint(token: String, endpoint: String) {
        val expected = settingsRepository.getOrCreatePushToken()
        if (token.isNotBlank() && token != expected) return
        val changed = settingsRepository.current.pushUnifiedEndpoint != endpoint
        settingsRepository.setPushUnifiedEndpoint(endpoint)
        mainHandler.post {
            _state.value = _state.value.copy(
                active = settingsRepository.current.pushEnabled,
                connected = true,
                endpointUrl = endpoint,
                statusDetail = "Ready"
            )
            logSink("UnifiedPush endpoint registered")
            if (changed) onEndpointChanged()
        }
    }

    fun onUnifiedPushRegistrationFailed(token: String) {
        val expected = settingsRepository.getOrCreatePushToken()
        if (token.isNotBlank() && token != expected) return
        mainHandler.post {
            _state.value = _state.value.copy(
                active = settingsRepository.current.pushEnabled,
                connected = false,
                statusDetail = "Registration failed"
            )
            logSink("UnifiedPush registration failed")
        }
    }

    fun onUnifiedPushUnregistered(token: String) {
        val expected = settingsRepository.getOrCreatePushToken()
        if (token.isNotBlank() && token != expected) return
        settingsRepository.setPushUnifiedEndpoint("")
        mainHandler.post {
            _state.value = _state.value.copy(
                connected = false,
                endpointUrl = "",
                statusDetail = "Unregistered"
            )
            logSink("UnifiedPush unregistered")
            onEndpointChanged()
        }
    }

    /**
     * A UnifiedPush message. With encrypted Web Push on, it must decrypt with this device's keys
     * (anything else is dropped), and a JSON payload with `"type":"cancel"` ends a wake-up instead
     * of starting one; otherwise the message itself is the wake-up, as before.
     */
    fun handleUnifiedPushMessage(bytes: ByteArray) {
        // "Look for new messages": a fixed word without content. It only makes the app ask its own server, so it
        // needs no encryption; whoever knows the push address could cause that check and nothing else.
        if (!settingsRepository.current.pushWebPushEncrypted || bytes.contentEquals(MESSAGE_WAKE)) {
            handleIncomingPushWake()
            return
        }
        val plain = WebPushCrypto.decrypt(bytes, sipAccountRepository.getOrCreateWebPushKeys())
        if (plain == null) {
            mainHandler.post { logSink("UnifiedPush: message not encrypted for this device, ignored") }
            return
        }
        val payload = runCatching { JSONObject(String(plain, Charsets.UTF_8)) }.getOrNull()
        if (payload?.optString("type") == "cancel") {
            mainHandler.post { logSink("UnifiedPush: wake-up cancelled") }
            return
        }
        handleIncomingPushWake()
    }

    fun handleIncomingPushWake() {
        acquireBriefWakeLock()
        // Start as early as possible inside the distributor's raise window:
        // startForegroundService is safe off the main thread, and the
        // mainHandler round-trip below may spend the ~5 s window.
        val startedAtMs = SystemClock.elapsedRealtime()
        val started = SipForegroundService.start(appContext)
        val generation = wakeRetryGeneration.incrementAndGet()
        mainHandler.post {
            val now = System.currentTimeMillis()
            _state.value = PushWakeRetry.wakeState(_state.value, now, started)
            logSink("Push wake received — waking SIP")
            if (!started) {
                val bindAgeMs = PushBindState.lastBindAgeMs(SystemClock.elapsedRealtime())
                val bindAge = if (bindAgeMs == null) "never bound" else "bind age $bindAgeMs ms"
                logSink("Push wake: SIP FGS start denied (distributor $bindAge)")
            }
            onWakeSip()
            if (!started) {
                scheduleWakeRetry(attempt = 0, startedAtMs = startedAtMs, generation = generation)
            }
        }
    }

    private fun scheduleWakeRetry(attempt: Int, startedAtMs: Long, generation: Int) {
        // A newer wake or stop() invalidates this chain: never restart SIP for it.
        if (generation != wakeRetryGeneration.get()) return
        val delayMs = PushWakeRetry.nextDelayMs(attempt, effectiveElapsedMs(startedAtMs))
        if (delayMs == null) {
            logSink("Push wake: SIP FGS start retry exhausted (attempt $attempt)")
            return
        }
        mainHandler.postDelayed({
            if (generation != wakeRetryGeneration.get()) return@postDelayed
            // Re-check at fire time: handler jitter must not start a retry
            // after the raise window is spent. Only the window boundary
            // matters here; requiring room for another full delay would skip
            // this attempt even though it is still inside the window.
            if (!PushWakeRetry.retryStartAllowed(effectiveElapsedMs(startedAtMs))) {
                logSink("Push wake: SIP FGS start retry window spent (attempt $attempt)")
                return@postDelayed
            }
            val ok = SipForegroundService.start(appContext)
            _state.value = PushWakeRetry.wakeState(_state.value, System.currentTimeMillis(), ok)
            if (ok) {
                logSink("Push wake: SIP FGS start succeeded on retry $attempt")
            } else {
                logSink("Push wake: SIP FGS start denied on retry $attempt")
                scheduleWakeRetry(attempt + 1, startedAtMs, generation)
            }
        }, delayMs)
    }

    /**
     * Elapsed time for the raise-window budget: the later of wake receipt and
     * the distributor's last still-live bind. A bind older than the window
     * lends no foreground importance, so it is ignored like no bind; with no
     * bind the wake receipt anchors the budget (the distributor may send
     * unbound and another exemption may still apply).
     */
    private fun effectiveElapsedMs(startedAtMs: Long): Long {
        val sinceWake = SystemClock.elapsedRealtime() - startedAtMs
        return PushWakeRetry.wakeWindowAnchorMs(
            sinceWake, PushBindState.lastBindAgeMs(SystemClock.elapsedRealtime())
        )
    }

    fun currentRfc8599Endpoint(): String? {
        val cfg = settingsRepository.current
        if (!cfg.pushEnabled || !cfg.pushRfc8599Enabled) return null
        val ep = when (cfg.pushMode) {
            PushMode.UNIFIED_PUSH -> cfg.pushUnifiedEndpoint
            PushMode.DIRECT_NTFY -> PushConfigHelper.buildDirectNtfyEndpoint(cfg.pushNtfyServerUrl, cfg.pushNtfyTopic)
        }
        return ep.takeIf { it.isNotBlank() }
    }

    /** What to paste in the PBX: the endpoint, or with encrypted Web Push the subscription JSON. */
    fun currentShareableEndpoint(): String {
        val cfg = settingsRepository.current
        val endpoint = currentDisplayEndpoint()
        if (endpoint.isBlank() || !cfg.pushWebPushEncrypted || cfg.pushMode != PushMode.UNIFIED_PUSH) return endpoint
        return WebPushCrypto.subscriptionJson(endpoint, sipAccountRepository.getOrCreateWebPushKeys())
    }

    fun currentDisplayEndpoint(): String {
        val cfg = settingsRepository.current
        return when (cfg.pushMode) {
            PushMode.UNIFIED_PUSH -> cfg.pushUnifiedEndpoint
            PushMode.DIRECT_NTFY -> PushConfigHelper.buildDirectNtfyEndpoint(cfg.pushNtfyServerUrl, cfg.pushNtfyTopic)
        }
    }

    private fun stopDirectClient() {
        directClient?.stop()
        directClient = null
        activeSseSignature = ""
    }

    private fun acquireBriefWakeLock() {
        runCatching {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EvenSteven:PushWake")
            wl.setReferenceCounted(false)
            wl.acquire(12_000L)
        }
    }

    private companion object {
        val MESSAGE_WAKE = "evensteven-messages".toByteArray()
    }
}
