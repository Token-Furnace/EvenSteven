package org.evensteven.phone.googlepush

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * FCM entry point (Google build only): Firebase instantiates this service,
 * so it reaches the running provider through [GooglePushHostRegistry],
 * mirroring the UnifiedPush receiver's static-holder pattern.
 *
 * [onMessageReceived] parses the data map and hands it to the provider's
 * deliver funnel ([GooglePushProvider.onMessage], the same path
 * [org.evensteven.phone.push.PushProvider.deliver] routes through), so a
 * wired host takes the identical wake-lock/schedule/state route as
 * UnifiedPush and a host-less provider still wakes through its callbacks.
 * Logging stays category-only ("Google push wake received" in the provider,
 * per the existing wake line conventions); data values are opaque and never
 * logged here or downstream.
 *
 * [onNewToken] persists the token through [GooglePushTokenStore] first, so a
 * token issued before the provider starts is never lost, then notifies the
 * registered provider (which stores it again idempotently and logs the
 * category line).
 *
 * With no registered host (provider not started / app killed without
 * registration) the event is dropped silently, exactly like a broadcast
 * arriving before app startup.
 */
class EvenStevenFirebaseMessagingService : FirebaseMessagingService() {

    override fun onMessageReceived(message: RemoteMessage) {
        val data = message.data
        GooglePushHostRegistry.current()?.onMessage(data)
    }

    override fun onNewToken(token: String) {
        GooglePushTokenStore(this).setToken(token)
        GooglePushHostRegistry.current()?.onNewToken(token)
    }
}
