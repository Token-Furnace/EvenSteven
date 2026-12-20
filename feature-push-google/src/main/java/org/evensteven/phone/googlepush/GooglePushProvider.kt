package org.evensteven.phone.googlepush

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import org.evensteven.phone.push.PushProvider
import org.evensteven.phone.push.PushProviderAvailability
import org.evensteven.phone.push.PushProviderHost
import org.evensteven.phone.push.PushProviderEvent
import org.evensteven.phone.push.PushProviderId
import org.evensteven.phone.push.PushProviderKind
import org.evensteven.phone.push.PushRuntimeState
import org.evensteven.phone.push.PushWakeCallbacks

/**
 * Optional Google (FCM) push transport behind the provider seam
 * ([PushProvider] in :feature-push, slice 7 part A).
 *
 * The provider is the wake transport itself: [id]/[kind] identify it as the
 * registry key (no settings mode exists yet - the FCM service selects this
 * provider through [GooglePushHostRegistry]), [availability] says what this build
 * can honestly do, [state] publishes its runtime state, start/stop own the
 * transport and [testWake]/[deliver] prove and feed the wake path.
 *
 * FCM events still arrive through [GooglePushHostRegistry] exactly as before:
 * the Firebase service is instantiated by Firebase, so it can only find its
 * host through the static holder. [onNewToken] keeps the token in
 * [GooglePushTokenStore] -- carried as (provider = "google", token), NOT through
 * [PushWakeCallbacks.onEndpointChanged]: its existing consumer ([PushSession])
 * stores the value in the UnifiedPush endpoint field and builds
 * `pn-provider=unifiedpush` SIP contact parameters from it. Until the seam
 * carries the provider kind, the token lives in [GooglePushTokenStore] only.
 *
 * No Firebase configuration in the build: [availability] is
 * [GooglePushAvailability.UNAVAILABLE_CONFIGURED], nothing is registered and
 * the state reports it -- never a fake success.
 */
open class GooglePushProvider(
    private val context: Context?,
    private val wakeCallbacks: PushWakeCallbacks,
    private val config: GooglePushConfig = googlePushConfigFromBuildConfig(),
    /**
     * The session wake path, when the app wires it: wakes then take the
     * identical lock/schedule/state route as UnifiedPush. Null keeps the
     * standalone callback path (tests, host-less embedding).
     */
    private val host: PushProviderHost? = null,
    /** Token lookup seam for tests; production reads [GooglePushTokenStore]. */
    private val tokenReader: () -> String = {
        context?.let { GooglePushTokenStore(it).token() }.orEmpty()
    },
    /** Token write seam for tests; production writes [GooglePushTokenStore]. */
    private val tokenWriter: (String) -> Unit = { token ->
        context?.let { GooglePushTokenStore(it).setToken(token) }
    },
) : PushProvider, GooglePushHost {

    override val id: PushProviderId = PushProviderId.GOOGLE

    override val kind: PushProviderKind = PushProviderKind.GOOGLE

    /** What this build can do, decided only by the build-injected config. */
    val googleAvailability: GooglePushAvailability get() = config.availability

    override fun availability(): PushProviderAvailability =
        when (config.availability) {
            GooglePushAvailability.AVAILABLE ->
                PushProviderAvailability.Available
            GooglePushAvailability.UNAVAILABLE_CONFIGURED ->
                PushProviderAvailability.NeedsConfiguration(
                    "Google push: no Firebase configuration in this build"
                )
        }

    private var started = false

    /**
     * Opt-out/switch-away/teardown mark: set by [stop], cleared by [start].
     * A stopped provider is inert on every entry point even when called
     * directly or still reachable through [GooglePushHostRegistry], while a
     * provider that was never started keeps the TEST-before-start contract
     * (pinned by GooglePushProviderTest: "start() is never called").
     * Volatile so a delivery thread never observes a stale false after
     * [stop] published the opt-out.
     */
    @Volatile private var stopped = false

    override fun state(): PushRuntimeState {
        // With the session wired the provider publishes the wake path's state,
        // exactly like the UnifiedPush/direct adapters; standalone (tests,
        // host-less embedding) it reports its own honest state with no
        // invented connected/endpoint values.
        val h = host
        if (h != null) return h.state
        val tokenReady = tokenReader().isNotBlank()
        return PushRuntimeState(
            active = started,
            connected = false,
            endpointUrl = "",
            statusDetail = when {
                !config.availability.isAvailable ->
                    "Google push: no Firebase configuration in this build"
                tokenReady -> "Google push: token ready"
                started -> "Google push: waiting for token"
                else -> "Google push: stopped"
            },
        )
    }

    /**
     * True when this instance can currently wake (not stopped and
     * available), mirroring the wake gate; the registry additionally
     * requires slotting. Used by the self-switch liveness check.
     */
    internal fun isLive(): Boolean = !stopped &&
        availability() == PushProviderAvailability.Available

    @Synchronized
    override fun start() {
        started = false
        val ctx = context
        if (ctx == null) {
            wakeCallbacks.log("Google push: no context, cannot start")
            // A failed start must not leave a stale registration behind: the
            // slot would keep routing FCM to a provider that is not started.
            GooglePushHostRegistry.unregister(this)
            return
        }
        // Production restart re-arms: only a start that can actually proceed
        // (real context) clears the stopped/opt-out state. A failed start
        // must not resurrect wake eligibility for a stopped provider.
        stopped = false
        if (!config.availability.isAvailable) {
            GooglePushHostRegistry.unregister(this)
            wakeCallbacks.log(
                "Google push: unavailable, no Firebase configuration in this build"
            )
            return
        }
        if (!initializeFirebaseApp()) {
            wakeCallbacks.log("Google push: FirebaseApp could not start")
            GooglePushHostRegistry.unregister(this)
            return
        }
        GooglePushHostRegistry.register(this)
        started = true
        // getInstance(FirebaseApp) is package-private in com.google.firebase.messaging;
        // start() initializes the DEFAULT app when none exists and reuses an
        // already-initialized one above; the public default-app instance is
        // the same one B targeted whenever that app is the default app.
        FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
            if (!task.isSuccessful) {
                if (!stopped) wakeCallbacks.log("Google push: token request failed")
                return@addOnCompleteListener
            }
            onNewToken(task.result)
        }
    }

    /**
     * Ensures the default Firebase app exists, initializing it from the
     * build-injected config when none is present yet; true when an app is
     * available. Extracted from [start] unchanged (same ordering, same
     * side effects). Test seam: subclasses override it to inject a start
     * failure without touching production wiring.
     */
    protected open fun initializeFirebaseApp(): Boolean {
        val ctx = context ?: return false
        val app = FirebaseApp.getApps(ctx).firstOrNull { it.name == FirebaseApp.DEFAULT_APP_NAME }
            ?: FirebaseApp.initializeApp(ctx, config.toFirebaseOptions())
        return app != null
    }

    @Synchronized
    override fun onNewToken(token: String) {
        if (token.isBlank()) return
        if (stopped) {
            // Opt-out / switch-away / teardown: persist the refresh silently
            // (a later re-enable keeps the token) with no wake side effects
            // and no readiness announcement; the transport never wakes here.
            tokenWriter(token)
            return
        }
        val ctx = context
        if (ctx == null) {
            wakeCallbacks.log("Google push: token dropped (no context)")
            return
        }
        if (availability() != PushProviderAvailability.Available) {
            // Build without Firebase configuration: persist silently, no
            // readiness announcement - an unavailable provider announces
            // nothing on any entry point.
            tokenWriter(token)
            return
        }
        tokenWriter(token)
        wakeCallbacks.log("Google push: token ready")
    }

    @Synchronized
    override fun onMessage(data: Map<String, String>) {
        // Wake-only: FCM data carries no UnifiedPush bytes, so the session's
        // decrypt/cancel rules do not apply; the wake lock/scheduling/state
        // update still go through the host when one is wired. Never log data.
        // A stopped (opt-out/switch-away/teardown) or build-unavailable
        // provider is inert even when called directly or still reachable
        // through the registry: nothing wakes, nothing is logged.
        if (!wakeAllowed()) return
        wakeViaHostOrCallbacks()
    }

    /**
     * Single wake funnel for every entry point (FCM service, [deliver],
     * [testWake]): with a host wired, the wake takes the identical
     * session route as UnifiedPush (wake lock, lastWakeAt, state);
     * without one, the standalone callback path (tests, host-less
     * embedding). The category log line never carries payload content.
     */
    private fun wakeViaHostOrCallbacks() {
        val h = host
        if (h != null) {
            h.deliverWake()
        } else {
            wakeCallbacks.startSipService()
            wakeCallbacks.onWakeSip()
        }
        wakeCallbacks.log("Google push wake received")
    }

    /**
     * Every inbound wake entry point ([onMessage], [deliver], [testWake])
     * funnels through this gate: a provider stopped by opt-out,
     * switch-away or teardown, or a build without Firebase configuration,
     * delivers nothing and wakes nothing even when called directly.
     * A provider that was never started keeps the TEST-before-start
     * contract; [stop] is what makes it inert, not the absence of [start].
     */
    private fun wakeAllowed(): Boolean =
        !stopped && availability() == PushProviderAvailability.Available

    /**
     * The settings TEST button: one synthetic wake, but only while this
     * provider is neither stopped nor build-unavailable -- otherwise nothing
     * is delivered and the caller shows the unavailable state. A provider
     * stopped by opt-out/switch-away is inert: the TEST button proves
     * nothing for a transport the user turned off.
     */
    @Synchronized
    override fun testWake(): Boolean {
        if (!wakeAllowed()) return false
        deliver(PushProviderEvent.Wake)
        return true
    }

    @Synchronized
    override fun deliver(event: PushProviderEvent) {
        if (!wakeAllowed()) return
        when (event) {
            PushProviderEvent.Wake -> wakeViaHostOrCallbacks()
            // Wake-only for Message too: the Google transport carries no
            // UnifiedPush message semantics, so the payload never enters
            // deliverMessage/decrypt/cancel - the same wake-only rule as
            // [onMessage] above, never message bytes.
            is PushProviderEvent.Message -> wakeViaHostOrCallbacks()
        }
    }

    @Synchronized
    override fun stop() {
        started = false
        stopped = true
        GooglePushHostRegistry.unregister(this)
    }
}

/**
 * Production construction seam: the app (slice 8 settings wiring) builds
 * the provider here with the real context and the PushSession host, so
 * FCM wakes take the identical session route as every other transport.
 */
fun createGooglePushProvider(
    context: Context,
    wakeCallbacks: PushWakeCallbacks,
    host: PushProviderHost?,
): GooglePushProvider = GooglePushProvider(
    context = context,
    wakeCallbacks = wakeCallbacks,
    host = host,
)

/** Firebase options from the build-injected config; all fields are non-secret ids/keys. */
fun GooglePushConfig.toFirebaseOptions(): FirebaseOptions =
    FirebaseOptions.Builder()
        .setApplicationId(applicationId)
        .setApiKey(apiKey)
        .setProjectId(projectId)
        .setGcmSenderId(senderId)
        .apply { if (storageBucket.isNotBlank()) setStorageBucket(storageBucket) }
        .build()

/** The configuration compiled into this build; empty strings on a bare build. */
fun googlePushConfigFromBuildConfig(): GooglePushConfig =
    GooglePushConfig(
        applicationId = BuildConfig.FIREBASE_APPLICATION_ID,
        apiKey = BuildConfig.FIREBASE_API_KEY,
        projectId = BuildConfig.FIREBASE_PROJECT_ID,
        senderId = BuildConfig.FIREBASE_SENDER_ID,
        storageBucket = BuildConfig.FIREBASE_STORAGE_BUCKET,
    )

/**
 * Where this install's FCM token is kept. Separate from the UnifiedPush
 * endpoint setting on purpose: the two are different provider kinds and the
 * PBX must be told which one a contact parameter means.
 */
class GooglePushTokenStore(context: Context) {

    private val prefs =
        context.getSharedPreferences("google_push", Context.MODE_PRIVATE)

    fun token(): String = prefs.getString(KEY_TOKEN, "").orEmpty()

    fun setToken(token: String) {
        prefs.edit().putString(KEY_TOKEN, token).apply()
    }

    private companion object {
        const val KEY_TOKEN = "fcm_token"
    }
}
