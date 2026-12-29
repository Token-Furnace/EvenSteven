package org.evensteven.phone.voicemail

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.telephony.PhoneNumberUtils
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import org.evensteven.phone.telecom.findContact
import org.evensteven.phone.telecom.homeCountry

/** Who left a message: [name] when saved as a contact, [number] as people write it here. Both null when hidden. */
data class VoicemailCaller(val name: String? = null, val number: String? = null)

internal fun callerShown(number: String?, contactName: String?, format: (String) -> String?): VoicemailCaller {
    if (number == null) return VoicemailCaller()
    return VoicemailCaller(contactName?.trim()?.ifEmpty { null }, format(number) ?: number)
}

/** The callers of [numbers], looked up off the main thread and again whenever a contact changes. */
@Composable
internal fun rememberCallers(numbers: Set<String>, subscriptionId: Int): State<Map<String, VoicemailCaller>> {
    val app = LocalContext.current.applicationContext
    return produceState(emptyMap(), numbers, subscriptionId) {
        val changed = Channel<Unit>(Channel.CONFLATED)
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                changed.trySend(Unit)
            }
        }
        // Without permission to read contacts there are no names, only numbers.
        val watching = runCatching {
            app.contentResolver.registerContentObserver(ContactsContract.Contacts.CONTENT_URI, true, observer)
        }.isSuccess
        try {
            do {
                value = withContext(Dispatchers.IO) { numbers.associateWith { lookUpCaller(app, it, subscriptionId) } }
            } while (watching && changed.receiveCatching().isSuccess)
        } finally {
            if (watching) app.contentResolver.unregisterContentObserver(observer)
        }
    }
}

internal fun lookUpCaller(app: Context, number: String, subscriptionId: Int): VoicemailCaller {
    val country = homeCountry(app, subscriptionId) ?: homeCountry(app)
    return callerShown(number, findContact(app, number).getOrNull()?.name) {
        PhoneNumberUtils.formatNumber(it, (country ?: "US").uppercase(Locale.ROOT))
    }
}
