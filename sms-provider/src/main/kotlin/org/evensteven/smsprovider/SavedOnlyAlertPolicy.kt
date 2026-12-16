package org.evensteven.smsprovider

/** A missing or unavailable contact never authorizes an alert. */
internal fun ContactLookup.isSavedContact(sender: String): Boolean = try {
    sender.isNotBlank() && lookup(sender) is ContactResult.Found
} catch (_: RuntimeException) {
    false
}
