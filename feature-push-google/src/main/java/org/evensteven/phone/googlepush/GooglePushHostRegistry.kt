package org.evensteven.phone.googlepush

/**
 * Process-wide entry point the FCM service uses to reach the running
 * provider. Mirrors [org.evensteven.phone.push.PushHostRegistry] for the
 * UnifiedPush receiver: the service is instantiated by Firebase, so it can
 * only find its host through a static holder.
 *
 * Registering nothing is a valid state: a message then wakes nothing and
 * logs nothing about its content.
 */
object GooglePushHostRegistry {

    @Volatile
    private var host: GooglePushHost? = null

    fun register(host: GooglePushHost) {
        this.host = host
    }

    /** Removes [host] only if it is still the registered one. */
    fun unregister(host: GooglePushHost) {
        if (this.host === host) this.host = null
    }

    fun current(): GooglePushHost? = host

    /** Test/teardown reset; the app itself never calls it. */
    fun clear() {
        host = null
    }
}

/** Receiver-to-app delegation for FCM events. */
interface GooglePushHost {
    /** A registration token was issued or refreshed. */
    fun onNewToken(token: String)

    /** A data message arrived; only the data map, never the notification payload. */
    fun onMessage(data: Map<String, String>)
}
