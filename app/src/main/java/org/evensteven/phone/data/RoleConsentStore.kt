package org.evensteven.phone.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager

/** What EvenSteven explains before it uses the data of a default-app role. */
enum class RoleConsent { CALLS, TEXTS }

/**
 * Role grants can arrive through Android settings without an explanation.
 * Keep agreement local to this installation, outside the settings backup.
 */
object RoleConsentStore {
    private const val PREFS = "role_consent"
    private const val CONTACTS = "contacts"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isAgreed(context: Context, consent: RoleConsent): Boolean =
        prefs(context).getBoolean(consent.name, false)

    fun setAgreed(context: Context, consent: RoleConsent, agreed: Boolean) {
        // Earlier role explanations did not mention contacts. Never infer
        // contacts agreement from a pre-existing CALLS or TEXTS preference.
        prefs(context).edit()
            .putBoolean(consent.name, agreed)
            .putBoolean("${consent.name}_contacts", agreed)
            .apply()
    }

    /** Contacts can also be used without making this the default app. */
    fun agreeToContacts(context: Context) {
        prefs(context).edit().putBoolean(CONTACTS, true).apply()
    }

    fun contactsAccess(context: Context): Boolean = with(prefs(context)) {
        getBoolean(CONTACTS, false) || RoleConsent.entries.any { getBoolean("${it.name}_contacts", false) }
    }

    fun canReadContacts(context: Context): Boolean =
        contactsAccess(context) &&
            context.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
}
