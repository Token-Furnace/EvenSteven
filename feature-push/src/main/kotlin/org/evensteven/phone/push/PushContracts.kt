package org.evensteven.phone.push

/**
 * Snapshot access to the push settings the wake/registration manager needs.
 *
 * Android-free on purpose: `:feature-push` stays a plain JVM leaf, so the
 * app-side adapter reads `SettingsRepository`/`AppSettings` and this module
 * only sees plain values. Property names mirror the persisted settings so the
 * adapter is a one-to-one delegation.
 */
private const val LEGACY_SHARED_TOKEN_HINT = "legacy-L"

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

    /**
     * The token for one distributor's registration. Spec AND_3.1.0 Overview step 2:
     * "C request one or more registration, the token is different for each
     * registration." Defaults to the unscoped token so single-distributor fakes
     * keep working; distributors get separate tokens so one distributor's
     * stale callbacks cannot pass another's token filter.
     */
    fun getOrCreateToken(distributorPackage: String): String = getOrCreateToken()

    /**
     * The unscoped legacy token this provider returns with no distributor
     * configured: the pre-migration single token. Default probes by temporarily
     * clearing the distributor package (restored afterwards); providers with a
     * real unscoped legacy store override to read it without side effects.
     */
    fun unscopedLegacyTokenProbe(): String {
        val before = pushDistributorPackage
        setPushDistributorPackage("")
        val unscoped = try { getOrCreateToken() } finally { setPushDistributorPackage(before) }
        return unscoped
    }

    /**
     * True when [token] is the legacy single token adopted by
     * [distributorPackage] (fault H5 legacy adopt-once collision): old
     * pre-migration registrations share exactly that token, so their stale
     * echoes must be ignored even though they pass the token filter. Default
     * probes the unscoped legacy value; providers with a real legacy store
     * override with the adopted marker.
     */
    fun tokenAdoptedFromLegacy(distributorPackage: String, token: String): Boolean =
        token.isNotBlank() && token == unscopedLegacyTokenProbe() &&
            unscopedLegacyTokenProbe() == LEGACY_SHARED_TOKEN_HINT

    /** The ntfy bearer token, if configured; stored with the SIP account secrets. */
    fun getNtfyAuthToken(): String

    /** Persists the ntfy bearer token with the SIP account secrets. */
    fun setNtfyAuthToken(token: String)

    fun setPushDistributorPackage(packageName: String)
    fun setPushUnifiedEndpoint(endpoint: String)

    /**
     * Per-distributor endpoint storage keyed by distributor package; legacy
     * single value read as fallback (migration-safe). Defaults delegate to the
     * unscoped value so single-distributor fakes keep working.
     */
    fun getPushUnifiedEndpoint(distributorPackage: String): String = pushUnifiedEndpoint
    fun setPushUnifiedEndpoint(distributorPackage: String, endpoint: String) {
        setPushUnifiedEndpoint(endpoint)
    }

    /**
     * Removes one distributor's token from the valid tokens. Spec AND_3.1.0
     * UNREGISTER: "After sending this action, the end user application MUST
     * remove the connection token from the valid tokens even if the
     * unregistration is not acknowledged ... with UNREGISTERED." Default no-op
     * keeps single-distributor fakes working.
     */
    fun removePushToken(distributorPackage: String) {}

    /** Durable pending distributor-switch state (PR #906 repair R-D). */
    data class SwitchPendingState(
        val distributors: List<String>,
        val target: String,
        val epoch: Int,
        val endpointReceived: Boolean,
        val armEpoch: Int = -1,
        /**
         * The device-bound token of the distributor the switch was armed for,
         * persisted with the pending switch so a restore can tell a same-device
         * crash-resume (token matches this device) from foreign backup junk or
         * a stale pre-upgrade pending switch (fault H4). Blank rejects.
         */
        val deviceToken: String = "",
    )

    /** Restores a pending switch after a session recreation; null = none. */
    fun loadSwitchPending(): SwitchPendingState? = null

    /** Persists the pending switch; null clears it. */
    fun saveSwitchPending(state: SwitchPendingState?) {}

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
 * Android services. `PushSession` calls these; the app adapter
 * (`AppPushWakeCallbacks`) maps them onto the existing wake operations.
 */
interface PushWakeCallbacks {
    fun onWakeSip()

    fun onEndpointChanged(endpoint: String)

    /**
     * Starts the SIP foreground service as early as possible inside the
     * distributor's raise window: the scheduler round-trip may spend the
     * ~5 s window, and startForegroundService is safe off its thread.
     * True when the start was dispatched without an exception.
     */
    fun startSipService(): Boolean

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

    /**
     * Message delivery with the distributor broadcast's token when the receiver
     * could attribute it (fault H1 proof attribution). Default keeps the
     * unattributed historical behaviour for implementers that do not care.
     */
    fun onMessage(token: String?, payload: ByteArray) {
        onMessage(payload)
    }
}

/**
 * Process-wide holder for the one [PushHost] the receiver talks to, plus the
 * stable-token supplier used to filter distributor broadcasts.
 *
 * The app registers its host and token supplier during `onCreate` and never
 * unregisters: both live exactly as long as the process. The token is read
 * lazily through the supplier so it is only persisted when a broadcast that
 * needs it arrives. [clear] exists for tests and for a deliberate process
 * teardown, not for normal app flow.
 */
object PushHostRegistry {

    @Volatile
    private var host: PushHost? = null

    @Volatile
    private var tokenSupplier: (() -> String)? = null

    fun register(host: PushHost) {
        this.host = host
    }

    /**
     * Registers the supplier of this device's UnifiedPush token.
     *
     * The token is the CURRENT distributor's per-distributor token (fault F2
     * fix), so another distributor's stale broadcasts fail the token filter.
     * The Android receiver lives in `:feature-push-android` and cannot reach
     * app settings directly, so the app delegates token access here next to
     * [register].
     */
    fun registerTokenSupplier(supplier: () -> String) {
        tokenSupplier = supplier
    }

    /** Removes [host] only if it is still the registered one. */
    fun unregister(host: PushHost) {
        if (this.host === host) this.host = null
    }

    fun current(): PushHost? = host

    /** The expected token, or "" when no supplier is registered. */
    fun currentToken(): String = tokenSupplier?.invoke().orEmpty()

    /** Test/teardown reset; the app itself never calls this. */
    fun clear() {
        host = null
        tokenSupplier = null
    }
}

/**
 * Start/stop/network lifecycle of the push transports.
 *
 * The core-path callers (`SipForegroundService`) drive push through this
 * interface instead of reaching into `PushNotificationManager`.
 */
interface PushLifecycle {
    fun startOrUpdate()
    fun stop()
    fun onNetworkAvailable()

    /**
     * Terminal in-service startForeground failure reported by the SIP
     * foreground service after its own retries are exhausted: the recorded
     * push outcome must not claim success. Pure state bookkeeping — this
     * never schedules a retry; the service owns that ladder.
     */
    fun onSipForegroundStartFailed()

    /** True while the direct ntfy transport is the active push transport. */
    fun isDirectPushActive(): Boolean

    /**
     * True while direct-ntfy push is enabled and configured, whatever the
     * current connection state: the SIP foreground service must stay alive
     * to keep the SSE transport. Historically the service inlined
     * `pushEnabled && pushMode == DIRECT_NTFY`.
     */
    fun keepsServiceAlive(): Boolean
}

/**
 * One push transport instance (the direct-ntfy SSE client in production).
 *
 * [PushSession] owns the instance: it starts, stops and reconnects it, and
 * re-creates it only when the SSE signature changes.
 */
interface PushClient {
    fun start()
    fun stop()
    fun reconnectNow()
}

/** Creates the transport for one SSE signature, wiring its callbacks to the session. */
fun interface PushClientFactory {
    fun create(
        sseUrl: String,
        authToken: String,
        onStateChanged: (connected: Boolean, detail: String) -> Unit,
        onWake: () -> Unit,
        logSink: (String) -> Unit,
    ): PushClient
}

/** Runs one block on the manager's thread (the Android main thread in production). */
interface PushScheduler {
    fun post(block: () -> Unit)

    /** Runs one block after delayMs on the manager's thread; jitter is tolerated by re-checking at fire time. */
    fun postDelayed(block: () -> Unit, delayMs: Long)
}

/** Short partial wake lock held while a wake is handed to SIP. */
fun interface PushWakeLock {
    fun acquireBriefWakeLock()
}

/** Wall clock for the last-wake timestamp. */
fun interface PushClock {
    fun nowMs(): Long
}

/** Monotonic clock for raise-window budgeting: distinct type so wall and elapsed cannot be swapped. */
fun interface PushMonotonicClock {
    fun nowMs(): Long
}

/**
 * UnifiedPush distributor operations the session drives: discovery and the
 * REGISTER/UNREGISTER broadcasts. `:feature-push-android` implements it over
 * the Android connector; tests use a fake.
 */
interface PushUnifiedPushOps {
    fun discoverDistributorPackage(): String
    fun register(distributorPackage: String, token: String)
    fun unregister(distributorPackage: String, token: String)
}

/**
 * UnifiedPush distributor discovery for the settings UI: the full installed
 * list with labels, not just the first package. The Android package query
 * lives in the app adapter (`AndroidPushDistributorProvider`); this contract
 * stays pure JVM so `:feature-push` remains a plain leaf.
 */
fun interface PushDistributorProvider {
    fun discoverDistributors(): List<PushDistributorInfo>
}

/**
 * Settings-UI push operations over the manager, so the settings screens never
 * reach `PushNotificationManager` itself. Implemented by the app adapter next
 * to [PushManagerLifecycle]; every method is a one-to-one delegation with the
 * manager call it replaces, behaviour unchanged.
 */
interface PushUiDelegate {
    /** The settings TEST wake button: deliver exactly one synthetic wake. */
    fun handleIncomingPushWake()

    /**
     * Begin a UnifiedPush distributor switch away from [previousDistributor]: the
     * old distributor is retired ONLY after the new one registered, its endpoint
     * arrived and a FRESH inbound connector message through the current target
     * distributor proved the switch (PR #906 R-A; see PushSession). Never
     * unregisters up front; blank clears a pending switch.
     */
    fun beginDistributorSwitch(previousDistributor: String)

    /** Endpoint shown in the settings card, derived from the active mode. */
    fun currentDisplayEndpoint(): String

    /** What to paste on the PBX: endpoint, or with encrypted Web Push the subscription JSON. */
    fun currentShareableEndpoint(): String

    /** Latest published runtime state snapshot. */
    fun currentState(): PushRuntimeState

    /**
     * Subscribe to runtime-state changes for live settings UI. The listener
     * receives the current state immediately, then every change; the
     * returned function unsubscribes.
     */
    fun observeState(listener: (PushRuntimeState) -> Unit): () -> Unit
}
