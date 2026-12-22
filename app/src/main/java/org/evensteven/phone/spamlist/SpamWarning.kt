package org.evensteven.phone.spamlist

import android.content.Context
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.screeningConfig
import org.evensteven.phone.screening.CallerCountry
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.ScreeningRules
import org.evensteven.phone.telecom.homeCountry
import org.evensteven.phone.telecom.screeningIdentity

/** The user's list entry for [number], whatever the user chose to do about it. */
internal fun spamListHit(context: Context, number: String?): SpamListHit? =
    EvenStevenApp.instance.spamLists.find(number, CallerCountry.plusOneOrNull(homeCountry(context)))

/**
 * Name of the list to warn about while [number] rings, or null. Contacts and
 * allowed numbers never get a warning, nor does a caller whose contact lookup failed.
 */
internal fun spamWarning(context: Context, number: String?): String? {
    val config = EvenStevenApp.instance.settingsRepository.current.screeningConfig
    if (!config.enabled || number == null || ScreeningRules.isAllowed(number, config)) return null
    val hit = spamListHit(context, number) ?: return null
    return hit.listName.takeIf { screeningIdentity(context, number) == CallerIdentity.Unsaved }
}
