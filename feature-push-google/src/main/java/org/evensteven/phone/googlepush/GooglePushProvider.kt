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
 * registry key and the settings choice, [availability] says what this build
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
class GooglePushProvider(
    private val context: Context,
    private val wakeCallbacks: PushWakeCallbacks,
    private val config: GooglePushConfig = googlePushConfigFromBuildConfig(),
    /**
     * The session wake path, when the app wires it: wakes then take the
     * identical lock/schedule/state route as UnifiedPush. Null keeps the
     * standalone callback path (tests, host-less embedding).
     */
    private val host: PushProviderHost? = null,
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

    override fun state(): PushRuntimeState {
        val tokenReady = GooglePushTokenStore(context).token().isNotBlank()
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

    override fun start() {
        started = false
        if (!config.availability.isAvailable) {
            GooglePushHostRegistry.unregister(this)
            wakeCallbacks.log(
                "Google push: unavailable, no Firebase configuration in this build"
            )
            return
        }
        val app = FirebaseApp.getApps(context).firstOrNull()
            ?: FirebaseApp.initializeApp(context, config.toFirebaseOptions())
        if (app == null) {
            wakeCallbacks.log("Google push: FirebaseApp could not start")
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
                wakeCallbacks.log("Google push: token request failed")
                return@addOnCompleteListener
            }
            onNewToken(task.result)
        }
    }

    override fun onNewToken(token: String) {
        if (token.isBlank()) return
        GooglePushTokenStore(context).setToken(token)
        wakeCallbacks.log("Google push: token ready")
    }

    override fun onMessage(data: Map<String, String>) {
        // Wake-only: FCM data carries no UnifiedPush bytes, so the session's
        // decrypt/cancel rules do not apply; the wake lock/scheduling/state
        // update still go through the host when one is wired. Never log data.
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
     * The settings TEST button: one synthetic wake, but only when this
     * build/provider is actually available -- otherwise nothing is
     * delivered and the caller shows the unavailable state.
     */
    override fun testWake(): Boolean {
        if (availability() != PushProviderAvailability.Available) return false
        deliver(PushProviderEvent.Wake)
        return true
    }

    override fun deliver(event: PushProviderEvent) {
        when (event) {
            PushProviderEvent.Wake -> onMessage(emptyMap())
            is PushProviderEvent.Message -> onMessage(emptyMap())
        }
    }

    override fun stop() {
        started = false
        GooglePushHostRegistry.unregister(this)
    }
}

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
