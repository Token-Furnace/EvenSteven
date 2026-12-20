package org.evensteven.phone.googlepush

import org.evensteven.phone.push.PushProviderAvailability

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

    /**
     * Switch the wake provider from [old] to [new] with failure-safe
     * ordering (stop/opt-out/switch semantics, #670 finding):
     * - [new]'s availability is checked BEFORE anything is stopped, so an
     *   unavailable new provider never touches the old route;
     * - [new] is started before [old] is stopped, so a success never leaves a
     *   window with the old transport stopped and the new one not yet live;
     * - a start failure rolls [new] back (inert + unregistered) and restores
     *   whoever held the slot before, so the old route keeps waking;
     * - only after [new] is live is [old] stopped, which makes [old] inert on
     *   every entry point even if something still calls it directly.
     * Returns true when [new] is live and [old] (when given) is stopped.
     */
    fun switchProvider(old: GooglePushProvider?, new: GooglePushProvider): Boolean {
        if (old === new) return true
        if (new.availability() != PushProviderAvailability.Available) {
            return false
        }
        val slotBefore = host
        try {
            new.start()
        } catch (t: Throwable) {
            new.stop()
            if (slotBefore != null && slotBefore !== new) register(slotBefore)
            return false
        }
        // [new.start] registers in production; make the slot hold [new] even
        // when the start was a no-op (host-less embedding), so the switch
        // always ends with exactly one registered provider: [new].
        if (host !== new) register(new)
        old?.stop()
        return true
    }
}

/** Receiver-to-app delegation for FCM events. */
interface GooglePushHost {
    /** A registration token was issued or refreshed. */
    fun onNewToken(token: String)

    /** A data message arrived; only the data map, never the notification payload. */
    fun onMessage(data: Map<String, String>)
}
