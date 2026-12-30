package org.evensteven.phone.telecom

import org.evensteven.phone.data.RoleConsentStore
import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.PhoneNumberMatch

/** One answer row of Android's PhoneLookup, including the number it belongs to. */
internal data class ContactAnswer(
    val name: String,
    val photoUri: String?,
    val number: String?,
)

/**
 * Contact saved under [phoneNumber], null when there is none, or the lookup
 * failure. Every PhoneLookup answer is walked and only an answer that is the
 * same complete number is kept (#1458); a failed query stays a failure, never
 * "not saved". [homeCountry] is the line's home country for SIM calls/texts;
 * SIP lines pass null.
 */
internal fun findContact(
    context: Context,
    phoneNumber: String,
    homeCountry: String? = null,
    answers: () -> List<ContactAnswer> = { queryPhoneLookup(context, phoneNumber) },
): Result<ResolvedContact?> = runCatching {
    check(RoleConsentStore.canReadContacts(context)) { "contacts unavailable" }
    val rows = answers()
    val chosen = PhoneNumberMatch.chooseAnswer(phoneNumber, homeCountry, rows.map { it.number })
    chosen?.let { ResolvedContact(name = rows[it].name, photoUri = rows[it].photoUri) }
}

private fun queryPhoneLookup(context: Context, phoneNumber: String): List<ContactAnswer> {
    val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(phoneNumber))
    val columns = arrayOf(
        ContactsContract.PhoneLookup.DISPLAY_NAME,
        ContactsContract.PhoneLookup.PHOTO_URI,
        ContactsContract.PhoneLookup.NUMBER,
    )
    val cursor = checkNotNull(context.contentResolver.query(uri, columns, null, null, null)) {
        "contacts provider gave no answer"
    }
    return cursor.use { rows ->
        buildList {
            while (rows.moveToNext()) {
                add(
                    ContactAnswer(
                        name = rows.getString(0).orEmpty(),
                        photoUri = rows.getString(1),
                        number = rows.getString(2),
                    )
                )
            }
        }
    }
}

/**
 * Whether screening may treat [phoneNumber] as a contact. "Not saved" is only
 * said after a successful lookup, so a failure never blocks a contact.
 */
internal fun screeningIdentity(
    context: Context,
    phoneNumber: String,
    homeCountry: String? = null,
    answers: () -> List<ContactAnswer> = { queryPhoneLookup(context, phoneNumber) },
): CallerIdentity {
    if (!RoleConsentStore.canReadContacts(context)) return CallerIdentity.ContactsUnavailable
    return findContact(context, phoneNumber, homeCountry, answers).fold(
        onSuccess = { if (it == null) CallerIdentity.Unsaved else CallerIdentity.Saved(it.name) },
        onFailure = { CallerIdentity.LookupError },
    )
}

/**
 * ScamCallCheck-only contact identity check across every SIM country (#958).
 *
 * Reads one consistent snapshot of the SIM countries ([carrierCountries]) and
 * checks contacts under every country in that snapshot. Any match across every
 * SIM country cancels lookup (Saved). Any unreadable country or read failure,
 * or no SIM countries / incomplete coverage at all, returns LookupError so the
 * caller sends nothing (fail-closed). Only when every SIM country yields a
 * clean Unsaved result does this return Unsaved. Ordinary screening stays on
 * [screeningIdentity] and is unchanged.
 */
internal fun screeningIdentityAcrossSimCountries(
    context: Context,
    phoneNumber: String,
    answers: () -> List<ContactAnswer> = { queryPhoneLookup(context, phoneNumber) },
): CallerIdentity {
    if (!RoleConsentStore.canReadContacts(context)) return CallerIdentity.ContactsUnavailable
    // One consistent snapshot of the SIM countries for the whole contact check:
    // incomplete/changed coverage never leaks into a later read.
    val complete = runCatching {
        (context.applicationContext as? EvenStevenApp)?.simRepository?.inventory?.value?.countries
    }.getOrNull() ?: return CallerIdentity.LookupError
    val countries = complete.values
        .map { it.trim().uppercase(java.util.Locale.ROOT) }
        .filter { it.isNotBlank() }
        .distinct()
    if (countries.isEmpty()) return CallerIdentity.LookupError
    var sawUnsaved = false
    for (country in countries) {
        val identity = findContact(context, phoneNumber, country, answers).fold(
            onSuccess = { if (it == null) CallerIdentity.Unsaved else CallerIdentity.Saved(it.name) },
            onFailure = { CallerIdentity.LookupError },
        )
        when (identity) {
            is CallerIdentity.Saved -> return identity
            CallerIdentity.ContactsUnavailable, CallerIdentity.LookupError -> return CallerIdentity.LookupError
            CallerIdentity.Unsaved -> sawUnsaved = true
        }
    }
    return if (sawUnsaved) CallerIdentity.Unsaved else CallerIdentity.LookupError
}

/** Snapshot for a whole history scan, including its read-back and grouping keys.
 *  Uses known (usable-line) countries so SMS/history grouping stays intact even
 *  when overall coverage is incomplete. Never use for contact-lookup gating. */
internal fun carrierCountries(context: Context): Map<Int, String> =
    (context.applicationContext as? EvenStevenApp)?.simRepository?.inventory?.value?.knownCountries.orEmpty()

/**
 * Distinct non-blank SIM country ISOs for ScamCallCheck contact matching (#958).
 * Returns null when coverage is incomplete/unreadable (fail-closed).
 */
internal fun simLookupHomeCountries(context: Context): List<String>? {
    val complete = runCatching {
        (context.applicationContext as? EvenStevenApp)?.simRepository?.inventory?.value?.countries
    }.getOrNull() ?: return null
    val list = complete.values
        .map { it.trim().uppercase(java.util.Locale.ROOT) }
        .filter { it.isNotBlank() }
        .distinct()
    return list.takeIf { it.isNotEmpty() }
}

internal fun homeCountry(context: Context, subscriptionId: Int): String? =
    carrierCountries(context)[subscriptionId]

/** Global settings have no selected line. Never guess from roaming or language. */
internal fun homeCountry(context: Context): String? {
    val lines = (context.applicationContext as? EvenStevenApp)?.simRepository?.inventory?.value?.lines.orEmpty()
    return lines.map { it.homeCountry }.distinct().singleOrNull()
}
