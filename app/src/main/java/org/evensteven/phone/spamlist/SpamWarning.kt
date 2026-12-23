package org.evensteven.phone.spamlist

import android.content.Context
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.screeningConfig
import org.evensteven.phone.screening.CallerCountry
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.LookupBudget
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.ScreeningRules
import org.evensteven.phone.telecom.homeCountry
import org.evensteven.phone.telecom.screeningIdentity

/** The user's list entry for [number], whatever the user chose to do about it. */
internal fun spamListHit(context: Context, number: String?): SpamListHit? =
    EvenStevenApp.instance.spamLists.find(number, CallerCountry.callingCode(homeCountry(context)))

/** An emergency centre calling back is never labelled, whatever number it uses. */
internal fun mayWarn(number: String, config: ScreeningConfig, afterEmergencyCall: Boolean): Boolean =
    config.enabled && !afterEmergencyCall && !ScreeningRules.isAllowed(number, config)

/** Only a caller who is surely no contact and was not dialled lately; a failed or late lookup gives no warning. */
internal fun isStranger(
    lookups: LookupBudget,
    recentlyDialled: () -> Boolean,
    identity: () -> CallerIdentity,
): Boolean = !lookups.within(true, recentlyDialled) &&
    lookups.within(CallerIdentity.LookupError, identity) == CallerIdentity.Unsaved

/**
 * Name of the list to warn about while [number] rings, or null. Contacts, allowed
 * and recently dialled numbers never get a warning, nor does a caller whose lookup
 * failed, and nobody does after an emergency call.
 */
internal fun spamWarning(context: Context, number: String?): String? {
    val settings = EvenStevenApp.instance.settingsRepository
    if (number == null || !mayWarn(number, settings.current.screeningConfig, settings.isAfterEmergencyCall())) return null
    val hit = spamListHit(context, number) ?: return null
    return hit.listName.takeIf {
        isStranger(
            LookupBudget(),
            recentlyDialled = { EvenStevenApp.instance.callLogRepository.wasRecentlyDialled(number) },
            identity = { screeningIdentity(context, number) },
        )
    }
}
