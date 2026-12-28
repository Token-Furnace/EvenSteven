package org.evensteven.phone.data

import android.content.Context

/** What EvenSteven explains before it uses the data of a default-app role. */
enum class RoleConsent { CALLS, TEXTS }

/**
 * Whether the user agreed to the use of call history ([RoleConsent.CALLS]) or
 * SIM texts ([RoleConsent.TEXTS]). Kept apart from the role itself, because a
 * role can also be given in Android's settings, without our explanation. Not
 * part of the settings backup: a new phone asks again.
 */
object RoleConsentStore {
    private const val PREFS = "role_consent"

    fun isAgreed(context: Context, consent: RoleConsent): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(consent.name, false)

    /**
     * Whether contacts may be read at all: the user agreed to the calls or the
     * texts explanation, both of which disclose the contacts use (approved
     * calls words bullet / pending texts wording). Until then no contacts read
     * may run, whatever the permission state.
     */
    fun contactsAccess(context: Context): Boolean =
        isAgreed(context, RoleConsent.CALLS) || isAgreed(context, RoleConsent.TEXTS)

    fun setAgreed(context: Context, consent: RoleConsent, agreed: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(consent.name, agreed).apply()
    }
}
