package org.evensteven.phone.spamlist

import android.content.Context
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.screeningConfig
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.CallerCountry
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.LookupBudget
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.ScreeningRules
import org.evensteven.phone.telecom.homeCountry
import org.evensteven.phone.telecom.screeningIdentity

/** The user's lists that name [number], whatever the user chose to do about them. */
internal fun spamListHits(number: String?, region: String?, phoneCountry: String? = null): List<SubscribedSpamList> =
    EvenStevenApp.instance.spamLists.find(number, CallerCountry.callingCode(region), phoneCountry)

/** An emergency centre calling back is never labelled, whatever number it uses. */
internal fun mayWarn(number: String, config: ScreeningConfig, afterEmergencyCall: Boolean, region: String? = null): Boolean =
    config.enabled && !afterEmergencyCall && !ScreeningRules.isAllowed(number, config, region)

/** Only a caller who is surely no contact and was not dialled lately; a failed or late lookup gives no warning. */
internal fun isStranger(
    lookups: LookupBudget,
    recentlyDialled: () -> Boolean,
    identity: () -> CallerIdentity,
): Boolean = !lookups.within(true, recentlyDialled) &&
    lookups.within(CallerIdentity.LookupError, identity) == CallerIdentity.Unsaved

/**
 * The list to name for a call on [lines]: one line, or every line it may be on while Android
 * does not say which. The strictest one counts; a list that is off there is not named.
 */
internal fun listToName(
    hits: List<SubscribedSpamList>,
    actions: ScreeningActions,
    lines: Collection<String>,
): SubscribedSpamList? = hits
    .map { list -> list to lines.minOf { actions.actionFor(it, list.rule) } }
    .filter { (_, action) -> action != CallAction.OFF }
    .maxByOrNull { (_, action) -> action }?.first

/**
 * Name of the list to warn about while [number] rings on [lines], or null. Contacts, allowed
 * and recently dialled numbers never get a warning, nor does a caller whose lookup
 * failed, and nobody does after an emergency call.
 */
internal fun spamWarning(context: Context, number: String?, lines: Collection<String>, region: String?): String? {
    val settings = EvenStevenApp.instance.settingsRepository
    if (number == null || !mayWarn(number, settings.current.screeningConfig, settings.isAfterEmergencyCall(), region)) return null
    val actions = EvenStevenApp.instance.effectiveScreeningConfig.actions
    val list = listToName(spamListHits(number, region, homeCountry(context)), actions, lines) ?: return null
    return list.offer.name.takeIf {
        isStranger(
            LookupBudget(),
            recentlyDialled = { EvenStevenApp.instance.callLogRepository.wasRecentlyDialled(number, region = region) },
            identity = { screeningIdentity(context, number, region) },
        )
    }
}
