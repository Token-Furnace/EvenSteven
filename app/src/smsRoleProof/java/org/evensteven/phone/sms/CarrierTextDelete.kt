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
     */
    fun forgetPrivate(threadKey: String?, smsIds: Set<Long>): Boolean
    /** One blocked text, or with null the whole blocked folder. False if any stayed. */
    fun deleteBlocked(id: Long?): Boolean
}

/**
 * Permanent deletion of SIM texts (issue #1014). True only when everything
 * asked for is gone: the result is read back, not taken from a delete count.
 */
internal class CarrierTextDelete(private val store: CarrierTextStore) {

    fun thread(threadKey: String): Boolean {
        if (!store.roleHeld()) return false
        if (threadKey == CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY) return store.deleteBlocked(null)
        if (!threadKey.startsWith("carrier:")) return false
        val sms = remove(mms = false) { it.filterValues { key -> key == threadKey }.keys }
        val mms = remove(mms = true) { it.filterValues { key -> key == threadKey }.keys }
        val all = sms.complete && mms.complete
        val copies = store.forgetPrivate(threadKey.takeIf { all }, sms.gone)
        return all && copies
    }

    fun message(messageId: String): Boolean {
        if (!store.roleHeld()) return false
        val kind = messageId.substringBefore(':')
        val id = messageId.substringAfter(':', "").substringBefore(':').toLongOrNull() ?: return false
        return when (kind) {
            "blocked" -> store.deleteBlocked(id)
            "mms" -> remove(mms = true) { setOf(id) }.complete
            "carrier" -> {
                val result = remove(mms = false) { setOf(id) }
                val copies = store.forgetPrivate(null, result.gone)
                result.complete && copies
            }
            else -> false
        }
    }

    private data class Removal(val complete: Boolean, val gone: Set<Long>)

    private fun remove(mms: Boolean, pick: (Map<Long, String>) -> Set<Long>): Removal {
        val targets = store.rows(mms)?.let(pick)?.toSet() ?: return Removal(false, emptySet())
        if (targets.isEmpty()) return Removal(true, emptySet())
        runCatching { store.delete(mms, targets) }
        val left = store.rows(mms)?.keys ?: return Removal(false, emptySet())
        val gone = targets - left
        return Removal(gone.size == targets.size, gone)
    }
}
