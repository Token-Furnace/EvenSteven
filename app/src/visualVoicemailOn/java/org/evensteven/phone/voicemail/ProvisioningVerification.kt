package org.evensteven.phone.voicemail

import org.evensteven.voicemail.omtp.VvmImapClient

/** Where the read-only binding of a provisioning verification survives process recreation. */
interface VerificationPersist {
    fun pending(): Boolean
    fun setPending(pending: Boolean)
}

/** The app's prefs hold the binding, so a killed process re-enters read-only until consent. */
class PrefsVerificationPersist(private val store: VoicemailStore) : VerificationPersist {
    override fun pending(): Boolean = store.verificationPending
    override fun setPending(pending: Boolean) {
        store.verificationPending = pending
    }
}

enum class ListingMode {
    READ_ONLY,
    NORMAL,
}

/** The mailbox session the listing dispatch talks to; the app adapts VvmImapClient to it. */
interface VoicemailMailboxSession {
    fun openReadOnly(): Long
    fun open(): Long
    fun markSeen(uid: Long)
}

/** VvmImapClient adapter used by the sync dispatch. */
class OmptMailboxSession(private val client: VvmImapClient) : VoicemailMailboxSession {
    override fun openReadOnly(): Long = client.examineInbox()
    override fun open(): Long = client.selectInbox()
    override fun markSeen(uid: Long) = client.markSeen(uid)
}

/**
 * Read-only binding of one provisioning verification: from its entry (activation sent, or a Ready
 * STATUS with new or changed credentials) until that provisioning's first inbox listing has
 * completed cleanly, remembered across process recreation so a plaintext-consent pause cannot turn
 * the retry into a writable sync. Until then listings open read-only and defer pending local heard
 * writes; after it, syncs keep normal read-write behaviour, and a process without an entry starts
 * ordinary, so an intended mark is never deferred by a stale flag.
 */
class ProvisioningVerification(private val persist: VerificationPersist) {

    init {
        // A process recreated mid-verification keeps the binding it persisted.
        persist.pending()
    }

    /** The provisioning verification begins: activation sent, or a carrier Ready STATUS. */
    fun provisioningEntry() {
        persist.setPending(true)
    }

    /** The provisioning's first listing completed cleanly: the read-only binding ends here. */
    fun cleanListing() {
        persist.setPending(false)
    }

    /** Turned off, forgotten or abandoned: no read-only binding without an entry. */
    fun abandon() {
        persist.setPending(false)
    }

    fun listing(): ListingMode = if (persist.pending()) ListingMode.READ_ONLY else ListingMode.NORMAL

    /**
     * Production dispatch of the pending heard writes before a listing: while the provisioning
     * verification is in flight the flush is deferred (no STORE at all); otherwise every pending
     * local heard write is flushed at the carrier first, as before.
     */
    fun flushPendingHeard(
        session: VoicemailMailboxSession,
        messages: List<SavedVoicemail>,
        onFlushed: (Long) -> Unit,
    ) {
        if (listing() == ListingMode.READ_ONLY) return
        messages.filter { it.heardNotSent && !it.onlyHere }.forEach { m ->
            session.markSeen(m.uid)
            onFlushed(m.uid)
        }
    }
}
