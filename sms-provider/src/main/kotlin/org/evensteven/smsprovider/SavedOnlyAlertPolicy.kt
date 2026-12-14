package org.evensteven.smsprovider

/** Outcome of a contacts lookup, including its real failure modes. */
sealed interface ContactResult {
    data object Found : ContactResult
    data object Missing : ContactResult
    data object TimedOut : ContactResult
    data object AccessRevoked : ContactResult
}

/** Injectable contacts adapter; the Android one queries ContactsContract. */
fun interface ContactLookup {
    fun lookup(sender: String): ContactResult
}

/** A missing or unavailable contact never authorizes an alert. */
internal fun ContactLookup.isSavedContact(sender: String): Boolean = try {
    sender.isNotBlank() && lookup(sender) is ContactResult.Found
} catch (_: RuntimeException) {
    false
}
