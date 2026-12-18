package org.evensteven.phone.push

/**
 * Pure UnifiedPush wire constants (#19 slice 2), extracted verbatim from
 * the app-side `UnifiedPushProtocol` Android adapter, which now aliases
 * these consts so existing callers are unchanged. Android-free so
 * `PushWakeDecision` can classify broadcasts without a Context receiver.
 */
object UnifiedPushConstants {

    const val ACTION_REGISTER = "org.unifiedpush.android.distributor.REGISTER"
    const val ACTION_UNREGISTER = "org.unifiedpush.android.distributor.UNREGISTER"

    const val ACTION_NEW_ENDPOINT = "org.unifiedpush.android.connector.NEW_ENDPOINT"
    const val ACTION_REGISTRATION_FAILED = "org.unifiedpush.android.connector.REGISTRATION_FAILED"
    const val ACTION_UNREGISTERED = "org.unifiedpush.android.connector.UNREGISTERED"
    const val ACTION_MESSAGE = "org.unifiedpush.android.connector.MESSAGE"

    const val EXTRA_APPLICATION = "application"
    const val EXTRA_TOKEN = "token"
    const val EXTRA_ENDPOINT = "endpoint"
    const val EXTRA_MESSAGE = "message"
    const val EXTRA_BYTES_MESSAGE = "bytesMessage"
    const val EXTRA_PI = "pi"
    const val EXTRA_FEATURES = "features"
    const val EXTRA_MESSAGE_FOR_DISTRIB = "message"
}
