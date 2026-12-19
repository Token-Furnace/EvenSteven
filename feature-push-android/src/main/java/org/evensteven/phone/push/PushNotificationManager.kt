package org.evensteven.phone.push

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Coordinates UnifiedPush (external distributor) and Direct ntfy (self-hosted SSE) push wake-up
 * for reliable incoming SIP calls with zero Google Play Services / Firebase.
 *
 * All decision logic lives in the pure [PushSession]; this Android class only
 * supplies the platform implementations (main-thread scheduler, wake lock,
 * UnifiedPush connector) and republishes the session state as a [StateFlow]
 * for the settings UI.
 */
class PushNotificationManager(
    context: Context,
    private val settings: PushSettingsProvider,
    webPushKeys: WebPushKeyProvider,
    wakeCallbacks: PushWakeCallbacks,
) {

    private val appContext = context.applicationContext

    private val unifiedPush = UnifiedPushConnectorOps(appContext)

    private val _state = MutableStateFlow(PushRuntimeState())
    val state: StateFlow<PushRuntimeState> = _state.asStateFlow()

    private val session = PushSession(
        settings = settings,
        wakeCallbacks = wakeCallbacks,
        unifiedPush = unifiedPush,
        clientFactory = PushClientFactory { sseUrl, authToken, onStateChanged, onWake, logSink ->
            DirectNtfyClient(sseUrl, authToken, onStateChanged, onWake, logSink)
        },
        scheduler = MainThreadScheduler(),
        wakeLock = PowerManagerWakeLock(appContext),
        clock = PushClock { System.currentTimeMillis() },
        webPushKeys = webPushKeys,
        onStateChanged = { _state.value = it },
    )

    /**
     * Every wake provider behind the one [PushProvider] interface, keyed by
     * id. The settings choice and TEST button (slice 8) read this registry;
     * an unavailable provider stays listed and reports its state instead of
     * falling back silently to another one.
     */
    val providers = PushProviderRegistry(
        listOf<PushProvider>(
            UnifiedPushProvider(session, settings, unifiedPush),
            DirectNtfyProvider(session, settings),
        )
    )

    fun startOrUpdate() = session.startOrUpdate()

    fun reregisterUnifiedPush() = session.reregisterUnifiedPush()

    fun unregisterUnifiedPushIfNeeded(previousDistributor: String) =
        session.unregisterUnifiedPushIfNeeded(previousDistributor)

    fun stop() = session.stop()

    fun onNetworkAvailable() = session.onNetworkAvailable()

    fun onUnifiedPushNewEndpoint(token: String, endpoint: String) =
        session.onUnifiedPushNewEndpoint(token, endpoint)

    fun onUnifiedPushRegistrationFailed(token: String) =
        session.onUnifiedPushRegistrationFailed(token)

    fun onUnifiedPushUnregistered(token: String) =
        session.onUnifiedPushUnregistered(token)

    fun handleUnifiedPushMessage(bytes: ByteArray) = session.handleUnifiedPushMessage(bytes)

    fun handleIncomingPushWake() = session.handleIncomingPushWake()

    fun currentRfc8599Endpoint(): String? = session.currentRfc8599Endpoint()

    fun currentShareableEndpoint(): String = session.currentShareableEndpoint()

    fun currentDisplayEndpoint(): String = session.currentDisplayEndpoint()
}

/** [PushScheduler] over the Android main looper, the thread the manager always posted to. */
private class MainThreadScheduler : PushScheduler {
    private val handler = Handler(Looper.getMainLooper())

    override fun post(block: () -> Unit) {
        handler.post(block)
    }
}

/** [PushWakeLock] over the same short partial wake lock the manager always took. */
private class PowerManagerWakeLock(private val context: Context) : PushWakeLock {
    override fun acquireBriefWakeLock() {
        runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EvenSteven:PushWake")
            wl.setReferenceCounted(false)
            wl.acquire(12_000L)
        }
    }
}

/** [PushUnifiedPushOps] over the Android UnifiedPush connector in this module. */
private class UnifiedPushConnectorOps(private val context: Context) : PushUnifiedPushOps {
    override fun discoverDistributorPackage(): String =
        UnifiedPushProtocol.discoverDistributors(context).firstOrNull()?.packageName.orEmpty()

    override fun register(distributorPackage: String, token: String) {
        UnifiedPushProtocol.sendRegister(context, distributorPackage, token)
    }

    override fun unregister(distributorPackage: String, token: String) {
        UnifiedPushProtocol.sendUnregister(context, distributorPackage, token)
    }
}
