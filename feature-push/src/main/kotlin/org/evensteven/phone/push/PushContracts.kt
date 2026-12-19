package org.evensteven.phone.push

/**
 * Snapshot access to the push settings the wake/registration manager needs.
 *
 * Android-free on purpose: `:feature-push` stays a plain JVM leaf, so the
 * app-side adapter reads `SettingsRepository`/`AppSettings` and this module
 * only sees plain values. Property names mirror the persisted settings so the
 * adapter is a one-to-one delegation.
 */
interface PushSettingsProvider {
    val pushEnabled: Boolean
    val pushMode: PushMode
    val pushDistributorPackage: String
    val pushUnifiedEndpoint: String
    val pushNtfyServerUrl: String
    val pushNtfyTopic: String
    val pushRfc8599Enabled: Boolean
    val pushWebPushEncrypted: Boolean

    /** The stable UnifiedPush token, created and persisted on first use. */
    fun getOrCreateToken(): String

    fun setPushDistributorPackage(packageName: String)
    fun setPushUnifiedEndpoint(endpoint: String)
    fun setPushNtfyTopic(topic: String)
}

/**
 * This device's Web Push subscription keys.
 *
 * The app adapter keeps them in encrypted storage; the contract exposes only
 * the value the crypto code needs.
 */
fun interface WebPushKeyProvider {
    fun getOrCreateKeys(): WebPushCrypto.Keys
}

/**
 * Side effects a wake path may need, injected instead of reaching for
 * Android services. Adopted by the core-path callers (`SipForegroundService`,
 * `BootReceiver`) in a later slice; defined here so the contracts are final.
 */
interface PushWakeCallbacks {
    fun onWakeSip()

    fun onEndpointChanged(endpoint: String)

    fun startSipService()

    /** One short category line, never message content or endpoint material. */
    fun log(category: String)
}

/**
 * Receiver-to-app delegation: what a UnifiedPush broadcast means for the
 * running application. Implemented by an app-side adapter over the existing
 * notification manager; the Android receiver holds no push logic itself.
 */
interface PushHost {
    fun onNewEndpoint(token: String, endpoint: String)
    fun onRegistrationFailed(token: String)
    fun onUnregistered(token: String)
    fun onMessage(payload: ByteArray)
}

/**
 * Process-wide holder for the one [PushHost] the receiver talks to.
 *
 * `EvenStevenApp` registers its host during `onCreate` and never unregisters:
 * the host lives exactly as long as the process. [clear] exists for tests and
 * for a deliberate process teardown, not for normal app flow.
 */
object PushHostRegistry {

    @Volatile
    private var host: PushHost? = null

    fun register(host: PushHost) {
        this.host = host
    }

    /** Removes [host] only if it is still the registered one. */
    fun unregister(host: PushHost) {
        if (this.host === host) this.host = null
    }

    fun current(): PushHost? = host

    /** Test/teardown reset; the app itself never calls this. */
    fun clear() {
        host = null
    }
}

/**
 * Start/stop/network lifecycle of the push transports.
 *
 * Defined now for the core-path callers that still drive
 * `PushNotificationManager` directly; they adopt this in a later slice
 * without changing behaviour.
 */
interface PushLifecycle {
    fun startOrUpdate()
    fun stop()
    fun onNetworkAvailable()

    /** True while the direct ntfy transport is the active push transport. */
    fun isDirectPushActive(): Boolean
}
