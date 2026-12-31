package org.evensteven.phone.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import org.evensteven.phone.sms.AndroidSmsRoleGate
import org.evensteven.phone.telecom.DefaultDialerHelper

/** What EvenSteven explains before it uses the data of a default-app role. */
enum class RoleConsent { CALLS, TEXTS }

/** Role-held state is the user's choice to use the matching role features. */
object RoleConsentStore {
    private const val PREFS = "role_consent"
    private const val CONTACTS = "contacts"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isAgreed(context: Context, consent: RoleConsent): Boolean = isRoleHeld(context, consent)

    private fun isRoleHeld(context: Context, consent: RoleConsent): Boolean = when (consent) {
        RoleConsent.CALLS -> DefaultDialerHelper.isDefaultDialer(context)
        RoleConsent.TEXTS -> AndroidSmsRoleGate(context).isSmsRoleHeld()
    }

    /**
     * The answer given on EvenSteven's own Agree / Not now screen. It decides only
     * whether the information pop-up is still needed, never whether data is used.
     */
    fun setAnswer(context: Context, consent: RoleConsent, agreed: Boolean) {
        prefs(context).edit()
            .putBoolean(consent.name, agreed)
            .putBoolean("${consent.name}_contacts", agreed)
            .apply()
    }

    /** #1605: an Agree from before the screen named contacts does not count. */
    fun agreedOnScreen(context: Context, consent: RoleConsent): Boolean = with(prefs(context)) {
        getBoolean(consent.name, false) && getBoolean("${consent.name}_contacts", false)
    }

    /** Contacts can also be used without making this the default app. */
    fun agreeToContacts(context: Context) {
        prefs(context).edit().putBoolean(CONTACTS, true).apply()
    }

    fun contactsAccess(context: Context): Boolean {
        if (prefs(context).getBoolean(CONTACTS, false)) return true
        return contactsAccessForRoles(
            explicitContacts = false,
            phoneRoleHeld = isRoleHeld(context, RoleConsent.CALLS),
            smsRoleHeld = isRoleHeld(context, RoleConsent.TEXTS),
        )
    }

    fun canReadContacts(context: Context): Boolean =
        contactsAccess(context) &&
            context.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
}

internal fun contactsAccessForRoles(
    explicitContacts: Boolean,
    phoneRoleHeld: Boolean,
    smsRoleHeld: Boolean,
): Boolean = explicitContacts || phoneRoleHeld || smsRoleHeld
