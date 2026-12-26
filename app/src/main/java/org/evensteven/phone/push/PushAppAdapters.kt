package org.evensteven.phone.push

import android.content.Context
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.SipAccountRepository

/**
 * App adapters for the `:feature-push` contracts.
 *
 * Each class is a one-to-one delegation over the existing repositories or
 * notification manager: no caching, no policy, no behaviour of its own. The
 * receiver delegation ([PushNotificationHost] + [PushHostRegistry]) and the
 * lifecycle/wake adapters are all wired now.
 */

/** [PushSettingsProvider] over the persisted app settings. */
class SettingsPushSettingsProvider(
    private val settingsRepository: SettingsRepository,
    private val sipAccountRepository: SipAccountRepository,
) : PushSettingsProvider {

    override val pushEnabled: Boolean
        get() = settingsRepository.current.pushEnabled
    override val pushMode: PushMode
        get() = settingsRepository.current.pushMode
    override val pushDistributorPackage: String
        get() = settingsRepository.current.pushDistributorPackage
    override val pushUnifiedEndpoint: String
        get() = settingsRepository.current.pushUnifiedEndpoint
    override val pushNtfyServerUrl: String
        get() = settingsRepository.current.pushNtfyServerUrl
    override val pushNtfyTopic: String
        get() = settingsRepository.current.pushNtfyTopic
    override val pushRfc8599Enabled: Boolean
        get() = settingsRepository.current.pushRfc8599Enabled
    override val pushWebPushEncrypted: Boolean
        get() = settingsRepository.current.pushWebPushEncrypted

    override fun getOrCreateToken(): String = settingsRepository.getOrCreatePushToken()

    override fun getOrCreateToken(distributorPackage: String): String =
        settingsRepository.getOrCreatePushToken(distributorPackage)

    override fun getPushUnifiedEndpoint(distributorPackage: String): String =
        settingsRepository.getPushUnifiedEndpoint(distributorPackage)

    override fun setPushUnifiedEndpoint(distributorPackage: String, endpoint: String) =
        settingsRepository.setPushUnifiedEndpoint(distributorPackage, endpoint)

    override fun removePushToken(distributorPackage: String) =
        settingsRepository.removePushToken(distributorPackage)

    override fun tokenAdoptedFromLegacy(distributorPackage: String, token: String): Boolean =
        settingsRepository.tokenAdoptedFromLegacy(distributorPackage, token)

    override fun loadSwitchPending(): PushSettingsProvider.SwitchPendingState? =
        settingsRepository.loadSwitchPending()

    override fun saveSwitchPending(state: PushSettingsProvider.SwitchPendingState?) =
        settingsRepository.saveSwitchPending(state)

    override fun getNtfyAuthToken(): String = sipAccountRepository.getNtfyAuthToken()

    override fun setNtfyAuthToken(token: String) = sipAccountRepository.setNtfyAuthToken(token)

    override fun setPushDistributorPackage(packageName: String) =
        settingsRepository.setPushDistributorPackage(packageName)

    override fun setPushUnifiedEndpoint(endpoint: String) =
        settingsRepository.setPushUnifiedEndpoint(endpoint)

    override fun setPushNtfyTopic(topic: String) =
        settingsRepository.setPushNtfyTopic(topic)
}

/** [WebPushKeyProvider] over the encrypted per-device keys in SIP storage. */
class SipAccountWebPushKeyProvider(
    private val sipAccountRepository: SipAccountRepository,
) : WebPushKeyProvider {
    override fun getOrCreateKeys(): WebPushCrypto.Keys =
        sipAccountRepository.getOrCreateWebPushKeys()
}

/** [PushHost] over [PushNotificationManager]; the Android receiver sees only this. */
class PushNotificationHost(
    private val manager: PushNotificationManager,
) : PushHost {

    override fun onNewEndpoint(token: String, endpoint: String) =
        manager.onUnifiedPushNewEndpoint(token, endpoint)

    override fun onRegistrationFailed(token: String) =
        manager.onUnifiedPushRegistrationFailed(token)

    override fun onUnregistered(token: String) =
        manager.onUnifiedPushUnregistered(token)

    override fun onMessage(payload: ByteArray) =
        manager.handleUnifiedPushMessage(payload)

    override fun onMessage(token: String?, payload: ByteArray) =
        manager.handleUnifiedPushMessage(payload, token)
}

/**
 * [PushWakeCallbacks] over the app's existing wake operations.
 *
 * The lambdas are the same ones `PushNotificationManager` already uses, so
 * moving callers onto this contract later cannot change what happens on wake.
 */
class AppPushWakeCallbacks(
    private val wakeSip: () -> Unit,
    private val endpointChanged: (String) -> Unit,
    private val startService: () -> Boolean,
    private val logSink: (String) -> Unit,
) : PushWakeCallbacks {

    override fun onWakeSip() = wakeSip()

    override fun onEndpointChanged(endpoint: String) = endpointChanged(endpoint)

    override fun startSipService(): Boolean = startService()

    override fun log(category: String) = logSink(category)
}

/**
 * [PushLifecycle] over [PushNotificationManager].
 *
 * [isDirectPushActive] is derived from the manager's published runtime state
 * (the private SSE client handle is deliberately not exposed); it is true
 * while direct-ntfy is the configured mode and the transport is active.
 */
class PushManagerLifecycle(
    private val manager: PushNotificationManager,
    private val settings: PushSettingsProvider,
) : PushLifecycle {

    override fun startOrUpdate() = manager.startOrUpdate()

    override fun stop() = manager.stop()

    override fun onNetworkAvailable() = manager.onNetworkAvailable()

    override fun onSipForegroundStartFailed() = manager.onSipForegroundStartFailed()

    override fun isDirectPushActive(): Boolean =
        settings.pushMode == PushMode.DIRECT_NTFY && manager.state.value.active

    override fun keepsServiceAlive(): Boolean =
        PushConfigHelper.isDirectPushEnabled(settings.pushEnabled, settings.pushMode)
}

/** [PushDistributorProvider] over the Android package query in :feature-push-android. */
class AndroidPushDistributorProvider(
    private val context: Context,
) : PushDistributorProvider {
    override fun discoverDistributors(): List<PushDistributorInfo> =
        UnifiedPushProtocol.discoverDistributors(context.applicationContext)
}

/**
 * [PushUiDelegate] over [PushNotificationManager]: the settings UI drives push
 * through this contract instead of reaching the manager directly.
 */
class ManagerPushUiDelegate(
    private val manager: PushNotificationManager,
) : PushUiDelegate {

    private val listeners = CopyOnWriteArrayList<(PushRuntimeState) -> Unit>()

    init {
        // Process-lifetime republication of the manager's runtime state: the
        // collector consumes the StateFlow's initial replay before any
        // listener subscribes, so observeState delivers exactly the current
        // snapshot plus later changes, never duplicates.
        CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            manager.state.collect { state -> listeners.forEach { it(state) } }
        }
    }

    override fun handleIncomingPushWake() = manager.handleIncomingPushWake()

    override fun beginDistributorSwitch(previousDistributor: String) =
        manager.beginDistributorSwitch(previousDistributor)

    override fun currentDisplayEndpoint(): String = manager.currentDisplayEndpoint()

    override fun currentShareableEndpoint(): String = manager.currentShareableEndpoint()

    override fun currentState(): PushRuntimeState = manager.state.value

    override fun observeState(listener: (PushRuntimeState) -> Unit): () -> Unit {
        listener(manager.state.value)
        listeners += listener
        return { listeners -= listener }
    }
}
