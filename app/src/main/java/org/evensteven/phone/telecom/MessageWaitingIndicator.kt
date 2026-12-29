package org.evensteven.phone.telecom

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * #1464 SIM message-waiting (voicemail waiting) indicator state.
 *
 * One platform listener per active subscription; [waitingBySubId] maps
 * subscription id -> waiting flag, rebuilt whenever the subscription set
 * changes. A refused registration, permission loss or platform absence
 * leaves the subscription absent from the map: the Recents badge simply
 * does not appear (fail-safe hidden, never a crash, never a notification).
 */
internal class MessageWaitingIndicator(
    private val platform: MessageWaitingPlatform
) {
    private val _waiting = MutableStateFlow<Map<Int, Boolean>>(emptyMap())
    val waitingBySubId: StateFlow<Map<Int, Boolean>> = _waiting.asStateFlow()

    @Volatile private var subscriptionsWatcher: AutoCloseable? = null
    private val registrations = LinkedHashMap<Int, AutoCloseable>()

    /** Starts tracking; safe to call once per process. */
    fun start() {
        if (subscriptionsWatcher != null) return
        subscriptionsWatcher = platform.onSubscriptionsChanged(::reconcile)
        reconcile()
    }

    /** Stops tracking and drops every registration. */
    fun stop() {
        subscriptionsWatcher?.close()
        subscriptionsWatcher = null
        synchronized(registrations) {
            registrations.values.forEach { runCatching { it.close() } }
            registrations.clear()
        }
        _waiting.value = emptyMap()
    }

    /** The subscription's voicemail number, or null when unreadable. */
    fun voiceMailNumber(subId: Int): String? = platform.voiceMailNumber(subId)

    private fun reconcile() {
        // A throwing platform (permission loss mid-flight, refused registration)
        // must fail safe to "no indicator", never take the tracker down.
        val active = runCatching { platform.activeSubscriptionIds() }.getOrDefault(emptySet())
        synchronized(registrations) {
            registrations.keys.filter { it !in active }.forEach { subId ->
                registrations.remove(subId)?.let { runCatching { it.close() } }
                _waiting.value = _waiting.value.minus(subId)
            }
            active.forEach { subId ->
                if (subId in registrations) return@forEach
                val close = runCatching {
                    platform.registerMessageWaiting(subId) { waiting ->
                        synchronized(registrations) {
                            val next = _waiting.value.toMutableMap().apply { put(subId, waiting) }
                            _waiting.value = next
                        }
                    }
                }.getOrNull() ?: return@forEach
                registrations[subId] = close
            }
        }
    }
}
