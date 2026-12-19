package org.evensteven.phone.push

import org.json.JSONObject

/**
 * Pure push transport session: the state machine behind `PushNotificationManager`.
 *
 * It owns the runtime state, the direct-ntfy client lifetime and the wake path,
 * and reaches the outside world only through the injected contracts
 * ([PushSettingsProvider], [PushWakeCallbacks], [PushUnifiedPushOps],
 * [PushClientFactory], [PushScheduler], [PushWakeLock], [PushClock],
 * [WebPushKeyProvider]), so it runs unchanged on a plain JVM with fakes
 * (see `PushSessionTest`). The Android module only supplies the real
 * implementations of those contracts.
 *
 * Behaviour is the historical `PushNotificationManager` behaviour, step for
 * step: disabled stops the client and publishes an inactive state; a mode
 * switch stops the other transport; an identical SSE signature keeps the
 * existing client; a changed server/topic/token stops then starts; network
 * return reconnects only direct mode while disconnected; teardown clears the
 * client and deactivates the state; endpoint/token mismatches are ignored;
 * Web Push decryption failure and `{"type":"cancel"}` suppress the wake while
 * a plain message wakes SIP.
 */
class PushSession(
    private val settings: PushSettingsProvider,
    private val wakeCallbacks: PushWakeCallbacks,
    private val unifiedPush: PushUnifiedPushOps,
    private val clientFactory: PushClientFactory,
    private val scheduler: PushScheduler,
    private val wakeLock: PushWakeLock,
    private val clock: PushClock,
    private val webPushKeys: WebPushKeyProvider,
    private val decrypt: (ByteArray, WebPushCrypto.Keys) -> ByteArray? = WebPushCrypto::decrypt,
    private val onStateChanged: (PushRuntimeState) -> Unit = {},
) : PushProviderHost {

    private var currentState = PushRuntimeState()
    private var directClient: PushClient? = null
    private var activeSseSignature: String = ""

    /** Latest published runtime state. */
    override val state: PushRuntimeState get() = currentState

    private fun publish(state: PushRuntimeState) {
        currentState = state
        onStateChanged(state)
    }

    override fun startOrUpdate() {
        if (!settings.pushEnabled) {
            stopDirectClient()
            publish(
                PushRuntimeState(
                    active = false,
                    connected = false,
                    endpointUrl = "",
                    statusDetail = "",
                )
            )
            return
        }
        when (settings.pushMode) {
            PushMode.UNIFIED_PUSH -> startUnifiedPush()
            PushMode.DIRECT_NTFY -> startDirectNtfy()
        }
    }

    private fun startUnifiedPush() {
        stopDirectClient()
        val configuredDistributor = settings.pushDistributorPackage
        val distributor = configuredDistributor.ifBlank {
            unifiedPush.discoverDistributorPackage()
        }
        if (distributor.isBlank()) {
            publish(
                PushRuntimeState(
                    active = true,
                    connected = false,
                    endpointUrl = settings.pushUnifiedEndpoint,
                    statusDetail = PushStatusText.NO_DISTRIBUTOR,
                )
            )
            return
        }
        if (distributor != configuredDistributor) {
            settings.setPushDistributorPackage(distributor)
        }
        val token = settings.getOrCreateToken()
        val existingEndpoint = settings.pushUnifiedEndpoint
        publish(
            PushRuntimeState(
                active = true,
                connected = existingEndpoint.isNotBlank(),
                endpointUrl = existingEndpoint,
                statusDetail = if (existingEndpoint.isNotBlank()) {
                    "Ready ($distributor)"
                } else {
                    "Registering with $distributor…"
                },
                lastWakeAtMs = currentState.lastWakeAtMs,
            )
        )
        unifiedPush.register(distributor, token)
    }

    private fun startDirectNtfy() {
        val topic = settings.pushNtfyTopic.ifBlank {
            PushConfigHelper.generateRandomTopic().also { settings.setPushNtfyTopic(it) }
        }
        val endpoint = PushConfigHelper.buildDirectNtfyEndpoint(settings.pushNtfyServerUrl, topic)
        val sseUrl = PushConfigHelper.buildDirectNtfySseUrl(settings.pushNtfyServerUrl, topic)
        if (endpoint.isEmpty() || sseUrl.isEmpty()) {
            stopDirectClient()
            publish(
                PushRuntimeState(
                    active = true,
                    connected = false,
                    endpointUrl = "",
                    statusDetail = PushStatusText.INVALID_NTFY_SERVER,
                )
            )
            return
        }
        val authToken = settings.getNtfyAuthToken()
        val signature = "$sseUrl|${authToken.hashCode()}"
        if (directClient != null && activeSseSignature == signature) {
            return
        }
        stopDirectClient()
        activeSseSignature = signature
        publish(
            PushRuntimeState(
                active = true,
                connected = false,
                endpointUrl = endpoint,
                statusDetail = "Connecting…",
                lastWakeAtMs = currentState.lastWakeAtMs,
            )
        )
        directClient = clientFactory.create(
            sseUrl = sseUrl,
            authToken = authToken,
            onStateChanged = { connected, detail ->
                scheduler.post {
                    if (!settings.pushEnabled || settings.pushMode != PushMode.DIRECT_NTFY) {
                        return@post
                    }
                    publish(
                        currentState.copy(
                            active = true,
                            connected = connected,
                            endpointUrl = endpoint,
                            statusDetail = detail,
                        )
                    )
                }
            },
            onWake = { handleIncomingPushWake() },
            logSink = { line -> scheduler.post { wakeCallbacks.log(line) } },
        ).also { it.start() }
    }

    fun reregisterUnifiedPush() {
        if (!settings.pushEnabled || settings.pushMode != PushMode.UNIFIED_PUSH) return
        val distributor = settings.pushDistributorPackage.ifBlank {
            unifiedPush.discoverDistributorPackage()
        }
        if (distributor.isBlank()) {
            startOrUpdate()
            return
        }
        val token = settings.getOrCreateToken()
        unifiedPush.register(distributor, token)
        wakeCallbacks.log("UnifiedPush: requested registration")
    }

    fun unregisterUnifiedPushIfNeeded(previousDistributor: String) {
        if (previousDistributor.isBlank()) return
        val token = settings.getOrCreateToken()
        unifiedPush.unregister(previousDistributor, token)
    }

    override fun stop() {
        stopDirectClient()
        publish(currentState.copy(active = false, connected = false))
    }

    fun onNetworkAvailable() {
        if (!settings.pushEnabled || settings.pushMode != PushMode.DIRECT_NTFY) return
        if (directClient != null && !currentState.connected) {
            directClient?.reconnectNow()
        } else if (directClient == null) {
            startOrUpdate()
        }
    }

    fun onUnifiedPushNewEndpoint(token: String, endpoint: String) {
        val expectedToken = settings.getOrCreateToken()
        if (token.isNotBlank() && token != expectedToken) return
        val changed = settings.pushUnifiedEndpoint != endpoint
        settings.setPushUnifiedEndpoint(endpoint)
        scheduler.post {
            publish(
                currentState.copy(
                    active = settings.pushEnabled,
                    connected = true,
                    endpointUrl = endpoint,
                    statusDetail = "Ready",
                )
            )
            wakeCallbacks.log("UnifiedPush endpoint registered")
            if (changed) wakeCallbacks.onEndpointChanged(endpoint)
        }
    }

    fun onUnifiedPushRegistrationFailed(token: String) {
        val expectedToken = settings.getOrCreateToken()
        if (token.isNotBlank() && token != expectedToken) return
        scheduler.post {
            publish(
                currentState.copy(
                    active = settings.pushEnabled,
                    connected = false,
                    statusDetail = "Registration failed",
                )
            )
            wakeCallbacks.log("UnifiedPush registration failed")
        }
    }

    fun onUnifiedPushUnregistered(token: String) {
        val expectedToken = settings.getOrCreateToken()
        if (token.isNotBlank() && token != expectedToken) return
        settings.setPushUnifiedEndpoint("")
        scheduler.post {
            publish(
                currentState.copy(
                    connected = false,
                    endpointUrl = "",
                    statusDetail = "Unregistered",
                )
            )
            wakeCallbacks.log("UnifiedPush unregistered")
            wakeCallbacks.onEndpointChanged("")
        }
    }

    /**
     * A UnifiedPush message. With encrypted Web Push on, it must decrypt with
     * this device's keys (anything else is dropped), and a JSON payload with
     * `"type":"cancel"` ends a wake-up instead of starting one; otherwise the
     * message itself is the wake-up.
     */
    fun handleUnifiedPushMessage(bytes: ByteArray) {
        if (!settings.pushWebPushEncrypted) {
            handleIncomingPushWake()
            return
        }
        val plain = decrypt(bytes, webPushKeys.getOrCreateKeys())
        if (plain == null) {
            scheduler.post {
                wakeCallbacks.log("UnifiedPush: message not encrypted for this device, ignored")
            }
            return
        }
        val payload = runCatching { JSONObject(String(plain, Charsets.UTF_8)) }.getOrNull()
        if (payload?.optString("type") == "cancel") {
            scheduler.post { wakeCallbacks.log("UnifiedPush: wake-up cancelled") }
            return
        }
        handleIncomingPushWake()
    }

    fun handleIncomingPushWake() {
        wakeLock.acquireBriefWakeLock()
        scheduler.post {
            publish(currentState.copy(lastWakeAtMs = clock.nowMs()))
            wakeCallbacks.log("Push wake received — waking SIP")
            wakeCallbacks.startSipService()
            wakeCallbacks.onWakeSip()
        }
    }

    /** [PushProviderHost]: a provider wake is the historical bare wake. */
    override fun deliverWake() = handleIncomingPushWake()

    /** [PushProviderHost]: a provider payload keeps the decrypt/cancel rules. */
    override fun deliverMessage(payload: ByteArray) = handleUnifiedPushMessage(payload)

    fun currentRfc8599Endpoint(): String? {
        if (!settings.pushEnabled || !settings.pushRfc8599Enabled) return null
        val endpoint = when (settings.pushMode) {
            PushMode.UNIFIED_PUSH -> settings.pushUnifiedEndpoint
            PushMode.DIRECT_NTFY ->
                PushConfigHelper.buildDirectNtfyEndpoint(settings.pushNtfyServerUrl, settings.pushNtfyTopic)
        }
        return endpoint.takeIf { it.isNotBlank() }
    }

    /** What to paste in the PBX: the endpoint, or with encrypted Web Push the subscription JSON. */
    fun currentShareableEndpoint(): String {
        val endpoint = currentDisplayEndpoint()
        if (endpoint.isBlank() ||
            !settings.pushWebPushEncrypted ||
            settings.pushMode != PushMode.UNIFIED_PUSH
        ) {
            return endpoint
        }
        return WebPushCrypto.subscriptionJson(endpoint, webPushKeys.getOrCreateKeys())
    }

    fun currentDisplayEndpoint(): String = when (settings.pushMode) {
        PushMode.UNIFIED_PUSH -> settings.pushUnifiedEndpoint
        PushMode.DIRECT_NTFY ->
            PushConfigHelper.buildDirectNtfyEndpoint(settings.pushNtfyServerUrl, settings.pushNtfyTopic)
    }

    private fun stopDirectClient() {
        directClient?.stop()
        directClient = null
        activeSseSignature = ""
    }
}
