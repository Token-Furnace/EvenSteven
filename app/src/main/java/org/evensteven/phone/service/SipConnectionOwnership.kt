package org.evensteven.phone.service

/** A duplicated Telecom connection can have the right call ID but still be a different object. */
internal fun <T : Any> Map<String, T>.ownsSipConnection(
    currentId: String?,
    callbackId: String?,
    connection: T
): Boolean = !callbackId.isNullOrBlank() && currentId == callbackId && get(callbackId) === connection
