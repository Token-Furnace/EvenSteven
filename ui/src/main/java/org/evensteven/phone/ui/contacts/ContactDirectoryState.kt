package org.evensteven.phone.ui.contacts

/**
 * Pure state holder for provider-derived contacts UI state.
 *
 * - Clears provider-derived contacts and selected contact on denial/revocation.
 * - Prevents an in-flight load from repopulating state after revocation (generation gate).
 * - Reloads on restoration without resurrecting stale rows (generation bump).
 *
 * Does NOT own favorites or user-entered dial strings; caller keeps those independent.
 */
class ContactDirectoryState<T> {
    var contacts: List<T> = emptyList()
        private set
    var selectedContact: T? = null
        private set
    var isAuthorized: Boolean = false
        private set
    var loadGeneration: Long = 0L
        private set

    /** Permission granted/restored: mark authorized and return a generation token for the load. */
    fun onPermissionGranted(): Long {
        isAuthorized = true
        loadGeneration += 1L
        return loadGeneration
    }

    /** Permission denied/revoked: clear provider-derived state and invalidate in-flight loads. */
    fun onPermissionRevoked() {
        isAuthorized = false
        loadGeneration += 1L
        contacts = emptyList()
        selectedContact = null
    }

    /** Apply loaded contacts only if still authorized and generation matches. */
    fun onContactsLoaded(generation: Long, loaded: List<T>) {
        if (!isAuthorized || generation != loadGeneration) return
        contacts = loaded
        if (selectedContact !in contacts) selectedContact = null
    }

    fun onContactSelected(contact: T?) {
        selectedContact = contact?.takeIf { isAuthorized && it in contacts }
    }

    fun clearSelectedContact() {
        selectedContact = null
    }
}
