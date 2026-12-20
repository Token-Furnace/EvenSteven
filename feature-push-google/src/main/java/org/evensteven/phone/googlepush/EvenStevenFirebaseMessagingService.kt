package org.evensteven.phone.googlepush

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * FCM entry point (Google build only): Firebase instantiates this service,
 * so it reaches the running provider through [GooglePushHostRegistry],
 * mirroring the UnifiedPush receiver's static-holder pattern.
 *
 * Message content is never logged here or in the provider beyond the
 * existing category-only wake line: data values are treated as opaque.
 * With no registered host (provider not started / app killed without
 * registration) the event is dropped silently, exactly like a broadcast
 * arriving before app startup.
 */
class EvenStevenFirebaseMessagingService : FirebaseMessagingService() {

    override fun onMessageReceived(message: RemoteMessage) {
        GooglePushHostRegistry.current()?.onMessage(message.data)
    }

    override fun onNewToken(token: String) {
        GooglePushHostRegistry.current()?.onNewToken(token)
    }
}
