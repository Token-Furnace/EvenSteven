package org.evensteven.phone.telecom

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.evensteven.phone.data.RoleConsentStore

/**
 * Saved contact name for a number or SIP address (#1489), matched by the
 * platform's PhoneLookup (same as SIM calls). Cached until the contacts
 * change; [changes] ticks then, so screens and notices redraw.
 * A failed lookup or missing permission gives null and is not cached.
 */
object ContactNames {
    private val cache = ConcurrentHashMap<String, String>()
    private val version = MutableStateFlow(0)
    val changes: StateFlow<Int> = version.asStateFlow()
    @Volatile private var observing = false

    fun nameFor(context: Context, address: String): String? {
        if (address.isBlank()) return null
        // Play submission: consent-gated reads nothing, cached or fresh.
        if (!RoleConsentStore.canReadContacts(context)) return null
        observe(context.applicationContext)
        val number = keyOf(address)
        val seen = version.value
        cache[number]?.let { return it.ifEmpty { null } }
        val result = findContact(context, number)
        if (result.isFailure) return null
        val name = result.getOrNull()?.name.orEmpty()
        if (seen == version.value) cache[number] = name
        return name.ifEmpty { null }
    }

    /** The name already looked up, for code that must not wait for the contacts provider. */
    fun cached(address: String, context: Context): String? {
        if (!RoleConsentStore.canReadContacts(context)) return null
        return cache[keyOf(address)]?.ifEmpty { null }
    }

    private fun keyOf(address: String) = address.removePrefix("sip:").substringBefore('@')

    /** Forget every name; also call after the contacts permission is granted. */
    fun invalidate() {
        cache.clear()
        version.update { it + 1 }
    }

    @Synchronized
    private fun observe(context: Context) {
        if (observing) return
        observing = runCatching {
            context.contentResolver.registerContentObserver(
                ContactsContract.AUTHORITY_URI, true,
                object : ContentObserver(Handler(Looper.getMainLooper())) {
                    override fun onChange(selfChange: Boolean) = invalidate()
                },
            )
        }.isSuccess
    }
}
