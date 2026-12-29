package org.evensteven.smsprovider

/** Outcome of a contacts lookup, including its real failure modes. */
sealed interface ContactResult {
    data object Found : ContactResult
    data object Missing : ContactResult
    data object TimedOut : ContactResult
    data object AccessRevoked : ContactResult
    /** Contacts use not agreed to yet: the lookup is skipped on purpose. */
    data object ConsentGated : ContactResult
}

/** Injectable contacts adapter; the Android one queries ContactsContract. */
fun interface ContactLookup {
    fun lookup(sender: String): ContactResult
}
