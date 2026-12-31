package org.evensteven.phone.messaging

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import java.util.concurrent.Executors
import org.evensteven.phone.telecom.ContactNames

/**
 * The saved contact name on a text notice that is already posted (#1489): the
 * notice goes out first, so a slow contacts provider never delays it.
 */
internal object TextNoticeNames {
    private const val TRIES = 5
    private const val WAIT_MS = 200L
    private val worker by lazy { Executors.newSingleThreadExecutor() }

    /**
     * Looks [addresses] up off this thread. When one is saved, posts [renamed]
     * over the notice [tag]/[id], quietly, unless that notice is gone by then.
     * [renamed] gets the lookup and must set only-alert-once. [guarded] runs the change, on a
     * thread of its choice, or drops it when the notice no longer holds.
     */
    fun update(
        context: Context,
        tag: String?,
        id: Int,
        addresses: List<String>,
        homeCountry: String? = null,
        guarded: (change: () -> Unit) -> Unit = { it() },
        renamed: ((String) -> String?) -> Notification,
    ) {
        val app = context.applicationContext ?: context
        worker.execute {
            runCatching {
                val names = addresses.associateWith { ContactNames.nameFor(app, it, homeCountry) }
                if (names.values.all { it == null }) return@execute
                val manager = app.getSystemService(NotificationManager::class.java) ?: return@execute
                fun listed() = manager.activeNotifications.any { it.tag == tag && it.id == id }
                // notify() is asynchronous: the notice may not be listed yet.
                repeat(TRIES) {
                    if (listed()) {
                        // Asked again: the change may run later than this.
                        guarded { if (listed()) manager.notify(tag, id, renamed { names[it] }) }
                        return@execute
                    }
                    Thread.sleep(WAIT_MS)
                }
            }
        }
    }
}
