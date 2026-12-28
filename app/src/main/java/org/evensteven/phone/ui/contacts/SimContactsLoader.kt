package org.evensteven.phone.ui.contacts

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import android.telephony.SubscriptionManager
import org.evensteven.phone.model.DeviceContact

/**
 * #1381 SIM-listing slice: best-effort SIM contact loader.
 *
 * Sources, per subscription: (a) the ICC ADN phone book provider
 * (`content://icc/adn/...`) and (b) contacts-provider phone rows whose account
 * type is `com.android.contacts.sim`. Overlap between sources (and with the
 * saved-contact query) is collapsed later by [mergeSimContacts].
 *
 * Honest limits: reading ICC ADN can require carrier privileges on some builds
 * and returns empty on an emulator without a SIM profile, and the SIM-account
 * filter only works where the provider exposes the account column; both
 * failures are expected-safe. Every source query runs inside its own
 * runCatching and a failure or an empty result only drops that source: this
 * loader never throws and never breaks the main contact list. Real-SIM
 * coverage can only be proven on device, never on an emulator.
 */
@SuppressLint("MissingPermission")
internal fun loadSimContacts(context: Context): List<DeviceContact> {
    val out = ArrayList<DeviceContact>()
    // Play submission: consent-gated loads nothing, whatever the permission.
    if (!org.evensteven.phone.data.RoleConsentStore.contactsAccess(context)) return out
    val subIds = activeSubscriptionIds(context)
    if (subIds.isEmpty()) {
        // No readable subscriptions: single query without a subId (default subscription).
        out += adnContacts(context, null)
        out += simAccountContacts(context, SubscriptionManager.getDefaultSubscriptionId())
    } else {
        for (subId in subIds) {
            out += adnContacts(context, subId)
            out += simAccountContacts(context, subId)
        }
    }
    return out
}

private fun activeSubscriptionIds(context: Context): List<Int> = runCatching {
    val manager = context.getSystemService(SubscriptionManager::class.java)
    manager?.activeSubscriptionInfoList?.mapNotNull { it.subscriptionId }.orEmpty()
}.getOrDefault(emptyList())

private fun adnContacts(context: Context, subId: Int?): List<DeviceContact> {
    val out = ArrayList<DeviceContact>()
    val uris = when {
        subId == null -> listOf("content://icc/adn")
        else -> listOf(
            "content://icc/adn/$subId",
            "content://icc/adn/subId/$subId"
        )
    }
    for (uriString in uris) {
        runCatching {
            val cursor = context.contentResolver.query(
                Uri.parse(uriString),
                arrayOf("name", "number"),
                null,
                null,
                null
            )
            cursor?.use { c ->
                val nameIndex = c.getColumnIndex("name")
                val numberIndex = c.getColumnIndex("number")
                if (nameIndex < 0 || numberIndex < 0) return@use
                while (c.moveToNext()) {
                    val name = c.getString(nameIndex).orEmpty()
                    val number = c.getString(numberIndex).orEmpty().trim()
                    if (number.isBlank()) continue
                    // The ADN provider hands out a stable per-record _id column;
                    // fall back to null (digits-only id) when it is absent.
                    val idIndex = c.getColumnIndex("_id")
                    val rowId = if (idIndex >= 0 && !c.isNull(idIndex)) c.getLong(idIndex) else null
                    val id = simContactId(
                        subId ?: SubscriptionManager.getDefaultSubscriptionId(),
                        rowId,
                        number
                    )
                    out.add(
                        DeviceContact(
                            id = id,
                            name = name,
                            number = number,
                            contactId = null
                        )
                    )
                }
            }
        }
    }
    return out
}

private fun simAccountContacts(context: Context, subId: Int): List<DeviceContact> {
    val out = ArrayList<DeviceContact>()
    // Whole query wrapped: when the account column does not resolve (or the
    // read is refused) this source simply yields nothing.
    runCatching {
        val cursor = context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.PHOTO_URI,
                ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                ContactsContract.CommonDataKinds.Phone._ID
            ),
            "account_type=?",
            arrayOf("com.android.contacts.sim"),
            null
        )
        cursor?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0).orEmpty()
                val number = c.getString(1).orEmpty().trim()
                if (number.isBlank()) continue
                val rowId = if (c.isNull(4)) null else c.getLong(4)
                val id = simContactId(subId, rowId, number)
                out.add(
                    DeviceContact(
                        id = id,
                        name = name,
                        number = number,
                        contactId = null
                    )
                )
            }
        }
    }
    return out
}
