package org.evensteven.phone.sms

import org.evensteven.phone.data.CarrierSmsHistoryMapper

/** What deleting SIM texts needs from the phone's stores. */
internal interface CarrierTextStore {
    fun roleHeld(): Boolean
    /** Row id to thread key for every row of the SMS or MMS table; null when it cannot be read. */
    fun rows(mms: Boolean): Map<Long, String>?
    fun delete(mms: Boolean, ids: Collection<Long>)
    /**
     * Removes the app's own copies of the SMS rows [smsIds] and, when
     * [threadKey] is given, every copy of that thread. False if any stayed.
     * Call it while the rows still exist: a copy whose link was lost is found
     * by the row's content.
     */
    fun forgetPrivate(threadKey: String?, smsIds: Set<Long>): Boolean
    /** Removes the in-memory cards of the MMS rows [mmsIds]. False if any stayed. Call it while the rows still exist: they hold the link. */
    fun forgetMmsCards(mmsIds: Set<Long>): Boolean
    /** Drops what the app keeps about rows that are gone: delivery reports and the [threads]' alerts. False if any stayed. */
    fun cleared(threads: Set<String>, smsIds: Set<Long>): Boolean
    /** One blocked text, or with null the whole blocked folder. False if any stayed. */
    fun deleteBlocked(id: Long?): Boolean
    /** A thread that only the in-memory MMS cards know (key "mms:..."). False if unknown or any stayed. */
    fun deleteMmsCards(threadKey: String): Boolean
}

/**
 * Permanent deletion of SIM texts (issue #1014). True only when everything
 * asked for is gone: the result is read back, not taken from a delete count.
 *
 * The app's own copy goes first and Android's row last. The row is what the
 * user sees, so after any failure the text is still on screen and can be
 * deleted again; the other order would hide it with its copy left on disk.
 */
internal class CarrierTextDelete(private val store: CarrierTextStore) {

    fun thread(threadKey: String): Boolean {
        if (!store.roleHeld()) return false
        if (threadKey == CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY) return store.deleteBlocked(null)
        if (threadKey.startsWith("mms:")) return store.deleteMmsCards(threadKey)
        if (!threadKey.startsWith("carrier:")) return false
        val sms = store.rows(mms = false)?.filterValues { it == threadKey } ?: return false
        val mms = store.rows(mms = true)?.filterValues { it == threadKey } ?: return false
        if (!store.forgetPrivate(threadKey, sms.keys)) return false
        if (mms.isNotEmpty() && !store.forgetMmsCards(mms.keys)) return false
        val smsGone = remove(mms = false, sms.keys)
        val mmsGone = remove(mms = true, mms.keys)
        val all = smsGone == sms.keys && mmsGone == mms.keys
        val alerts = if (all || smsGone.isNotEmpty() || mmsGone.isNotEmpty()) setOf(threadKey) else emptySet()
        return store.cleared(alerts, smsGone) && all
    }

    /** SMS and MMS rows that [thread] would remove for a "carrier:" key; null when unreadable. */
    fun size(threadKey: String): Int? {
        val sms = store.rows(mms = false) ?: return null
        val mms = store.rows(mms = true) ?: return null
        return sms.values.count { it == threadKey } + mms.values.count { it == threadKey }
    }

    fun message(messageId: String): Boolean {
        if (!store.roleHeld()) return false
        val kind = messageId.substringBefore(':')
        val id = messageId.substringAfter(':', "").substringBefore(':').toLongOrNull() ?: return false
        return when (kind) {
            "blocked" -> store.deleteBlocked(id)
            "mms" -> row(mms = true, id)
            "carrier" -> row(mms = false, id)
            else -> false
        }
    }

    private fun row(mms: Boolean, id: Long): Boolean {
        val threadKey = (store.rows(mms) ?: return false)[id]
        val copiesGone = if (mms) store.forgetMmsCards(setOf(id)) else store.forgetPrivate(null, setOf(id))
        if (!copiesGone) return false
        if (remove(mms, setOf(id)).isEmpty()) return false
        // A text is deleted from its open thread, so that thread's alert has been read.
        return store.cleared(setOfNotNull(threadKey), if (mms) emptySet() else setOf(id))
    }

    /** The [targets] that are really gone afterwards; none when that cannot be read back. */
    private fun remove(mms: Boolean, targets: Set<Long>): Set<Long> {
        if (targets.isEmpty()) return emptySet()
        runCatching { store.delete(mms, targets) }
        val left = store.rows(mms)?.keys ?: return emptySet()
        return targets - left
    }
}
