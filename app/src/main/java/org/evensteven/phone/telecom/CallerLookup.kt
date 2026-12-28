package org.evensteven.phone.telecom

import org.evensteven.phone.data.RoleConsentStore
import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import android.telephony.TelephonyManager
import java.util.Locale
import org.evensteven.phone.screening.CallerIdentity

/** Contact saved under [phoneNumber], null when there is none, or the lookup failure. */
internal fun findContact(context: Context, phoneNumber: String): Result<ResolvedContact?> = runCatching {
    check(RoleConsentStore.canReadContacts(context)) { "contacts unavailable" }
    val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(phoneNumber))
    val columns = arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME, ContactsContract.PhoneLookup.PHOTO_URI)
    val cursor = checkNotNull(context.contentResolver.query(uri, columns, null, null, null)) {
        "contacts provider gave no answer"
    }
    cursor.use {
        if (!it.moveToFirst()) return@use null
        ResolvedContact(name = it.getString(0).orEmpty(), photoUri = it.getString(1))
    }
}

/**
 * Whether screening may treat [phoneNumber] as a contact. "Not saved" is only
 * said after a successful lookup, so a failure never blocks a contact.
 */
internal fun screeningIdentity(context: Context, phoneNumber: String): CallerIdentity {
    if (!RoleConsentStore.canReadContacts(context)) return CallerIdentity.ContactsUnavailable
    return findContact(context, phoneNumber).fold(
        onSuccess = { if (it == null) CallerIdentity.Unsaved else CallerIdentity.Saved(it.name) },
        onFailure = { CallerIdentity.LookupError },
    )
}

/** This phone's own country: its SIM, else the network, else the language setting. */
internal fun homeCountry(context: Context): String? {
    val telephony = context.getSystemService(TelephonyManager::class.java)
    // The telephony getters may throw on a device without telephony.
    return sequenceOf(
        { telephony?.simCountryIso },
        { telephony?.networkCountryIso },
        { Locale.getDefault().country },
    )
        .map { runCatching(it).getOrNull() }
        .firstOrNull { !it.isNullOrBlank() }
        ?.uppercase(Locale.ROOT)
}
