package org.novadialer.phone.push

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import org.novadialer.phone.data.SettingsRepository
import org.novadialer.phone.data.SipAccountRepository
import org.novadialer.phone.service.SipForegroundService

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
    private val onWakeSip: (source: String, detail: String) -> Unit
) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(PushRuntimeState())
    val state: StateFlow<PushRuntimeState> = _state.asStateFlow()

    private var directClient: DirectNtfyClient? = null
    private var activeSseSignature: String = ""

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
                    onWake = { preview ->
                        handleIncomingPushWake("ntfy", preview)
                    },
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
        logSink("UnifiedPush: requested registration from $dist")
    }

    fun unregisterUnifiedPushIfNeeded(previousDistributor: String) {
        if (previousDistributor.isBlank()) return
        val token = settingsRepository.getOrCreatePushToken()
        UnifiedPushProtocol.sendUnregister(appContext, previousDistributor, token)
    }

    fun stop() {
        stopDirectClient()
        _state.value = _state.value.copy(active = false, connected = false)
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

    fun onUnifiedPushRegistrationFailed(token: String, reason: String) {
        val expected = settingsRepository.getOrCreatePushToken()
        if (token.isNotBlank() && token != expected) return
        mainHandler.post {
            _state.value = _state.value.copy(
                active = settingsRepository.current.pushEnabled,
                connected = false,
                statusDetail = reason
            )
            logSink("UnifiedPush registration failed: $reason")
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
        if (!settingsRepository.current.pushWebPushEncrypted) {
            handleIncomingPushWake("UnifiedPush", String(bytes, Charsets.UTF_8).take(80))
            return
        }
        val plain = WebPushCrypto.decrypt(bytes, sipAccountRepository.getOrCreateWebPushKeys())
        if (plain == null) {
            mainHandler.post { logSink("UnifiedPush: message not encrypted for this device, ignored") }
            return
        }
        val payload = runCatching { JSONObject(String(plain, Charsets.UTF_8)) }.getOrNull()
        if (payload?.optString("type") == "cancel") {
            mainHandler.post { logSink("UnifiedPush: wake-up cancelled (${payload.optString("reason")})") }
            return
        }
        val caller = listOf(payload?.optString("callerName"), payload?.optString("callerNumber"))
            .filterNot { it.isNullOrBlank() }.joinToString(" ")
        handleIncomingPushWake("Web Push", caller.ifBlank { "encrypted" })
    }

    fun handleIncomingPushWake(source: String, payloadPreview: String) {
        acquireBriefWakeLock()
        mainHandler.post {
            val now = System.currentTimeMillis()
            _state.value = _state.value.copy(lastWakeAtMs = now)
            logSink("Push wake received ($source${if (payloadPreview.isNotBlank()) ": $payloadPreview" else ""}) — waking SIP")
            SipForegroundService.start(appContext)
            onWakeSip(source, payloadPreview)
        }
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
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NovaDialer:PushWake")
            wl.setReferenceCounted(false)
            wl.acquire(12_000L)
        }
    }
}
